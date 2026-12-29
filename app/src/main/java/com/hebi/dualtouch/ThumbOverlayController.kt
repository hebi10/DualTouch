package com.hebi.dualtouch

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.widget.Toast
import com.hebi.dualtouch.core.InputRecovery
import com.hebi.dualtouch.core.ThumbMenuAction
import com.hebi.dualtouch.core.ThumbMenuActions
import com.hebi.dualtouch.core.directionLabel
import com.hebi.dualtouch.core.ThumbMenuState
import com.hebi.dualtouch.core.ThumbUiState
import java.util.Locale
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowInsets
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.hebi.dualtouch.core.CalibrationOffset
import com.hebi.dualtouch.core.SafetyAssessment
import com.hebi.dualtouch.core.AppPairApproval
import com.hebi.dualtouch.core.BlockedWindowArea
import com.hebi.dualtouch.core.BlockedWindowDetail
import com.hebi.dualtouch.core.BlockedWindowLayerRelation
import com.hebi.dualtouch.core.AttachedOverlay
import com.hebi.dualtouch.core.ConnectionStage
import com.hebi.dualtouch.core.PairSearch
import com.hebi.dualtouch.core.MENU_SETTLE_MS
import com.hebi.dualtouch.core.mayRefreshUnresolvedSearch
import com.hebi.dualtouch.core.ExtraAppWindowBlockReason
import com.hebi.dualtouch.core.SafetyIssue
import com.hebi.dualtouch.core.SamsungPaneLayer
import com.hebi.dualtouch.core.SamsungWindowBlockReason
import com.hebi.dualtouch.core.WindowControlBlockReason
import com.hebi.dualtouch.core.WindowSafetyPolicy
import com.hebi.dualtouch.core.CalibrationGuide
import com.hebi.dualtouch.core.GuideAxis
import com.hebi.dualtouch.core.SplitOrientation
import com.hebi.dualtouch.core.CoordinateMapper
import com.hebi.dualtouch.core.ScreenRect
import com.hebi.dualtouch.core.TapPoint
import com.hebi.dualtouch.core.ThumbReferenceMotion
import com.hebi.dualtouch.core.TouchSide
import com.hebi.dualtouch.core.WindowPair
import com.hebi.dualtouch.core.source
import com.hebi.dualtouch.core.target
import kotlin.math.abs
import kotlin.math.max

// Read only live, locally attached top-level controls. Never infer ownership from position.
internal fun View.attachedOverlay(controllerPackage: String): AttachedOverlay? {
    if (!isAttachedToWindow || !isShown) return null
    val displayId = display?.displayId ?: return null
    val node = runCatching { createAccessibilityNodeInfo() }.getOrNull() ?: return null
    if (node.windowId < 0 || node.packageName?.toString() != controllerPackage) return null
    return AttachedOverlay(node.windowId, displayId)
}

internal data class PairFailureNotice(val label: String, val assessment: SafetyAssessment)

private fun SafetyAssessment.withoutInspectionTime() =
    if (diagnostics == null) this else copy(diagnostics = diagnostics.copy(
        elapsedMs = 0, breakdown = null, freshReads = 0, approvalTiming = null))

internal fun pairFailureNotices(current: SafetyAssessment, previous: PairFailureNotice?): List<PairFailureNotice> =
    buildList {
        if (previous != null && current.withoutInspectionTime() == previous.assessment.withoutInspectionTime()) {
            add(previous.copy(assessment = current))
        } else {
            if (!current.allowed) add(PairFailureNotice("현재 검색", current))
            if (previous != null) add(previous)
        }
    }

internal fun connectionInspectionSummary(assessment: SafetyAssessment): String? {
    val info = assessment.diagnostics ?: return null
    val stage = when (info.stage) {
        ConnectionStage.SEARCH -> "첫 검색"
        ConnectionStage.REFRESH -> "재검색"
        ConnectionStage.APPROVAL -> "연결 승인"
        ConnectionStage.START -> "실행"
    }
    val timing = if (info.timedOut) "${info.elapsedMs}ms · 시간 초과" else "${info.elapsedMs}ms"
    val counts = if (info.appWindows < 0 || info.focusedApps < 0) "창 목록 확인 불가"
        else "앱 창 ${info.appWindows}개 · 포커스 ${info.focusedApps}개"
    val reads = if (info.freshReads > 0) " · 재검사 ${info.freshReads}회" else ""
    return buildString {
        append("$stage $timing · $counts$reads")
        info.approvalTiming?.let {
            append("\n검사 대기 ${it.queueMs}ms · 검사 ${it.inspectionMs}ms · 결과 전달 ${it.deliveryMs}ms")
        }
        val work = info.breakdown ?: return@buildString
        if (info.freshReads > 0) append("\n마지막 검사")
        append("\n창 목록 ${work.windowsMs}ms · 앱 확인 ${work.appRootMs}ms · 오버레이 ${work.overlayRootMs}ms")
        if (info.stage.requiresInputCheck) {
            append("\n입력 포커스 ${work.focusMs}ms · 창 ${work.checkedWindows}개 확인")
            if (work.unavailableWindows > 0) append(" · ${work.unavailableWindows}개 읽기 실패")
        }
    }
}

internal fun overlayGuidance(assessment: SafetyAssessment): String =
    if (assessment.diagnostics?.confirmedForeignOverlay == true) {
        "다른 접근성 오버레이가 있어 연결할 수 없습니다. 다른 앱의 플로팅 창을 닫고 다시 검색해 주세요."
    } else {
        "플로팅 창이 어느 앱에 속하는지 확인하지 못했습니다. 잠시 후 다시 검색해 주세요."
    }

private fun windowTypeLabel(type: Int?): String? = when (type) {
    AccessibilityWindowInfo.TYPE_APPLICATION -> "앱 창"
    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "키보드"
    AccessibilityWindowInfo.TYPE_SYSTEM -> "시스템 창"
    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "접근성 오버레이"
    AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "분할 경계"
    AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY -> "화면 확대 오버레이"
    AccessibilityWindowInfo.TYPE_WINDOW_CONTROL -> "창 조절 영역"
    else -> null
}

internal fun windowPositionLabel(area: BlockedWindowArea, candidate: Boolean = false): String {
    val pane = if (candidate) "분할 후보" else "앱"
    val pair = if (candidate) "분할 후보" else "분할 앱"
    return when (area) {
        BlockedWindowArea.LEFT -> "왼쪽 $pane 영역과 겹침"
        BlockedWindowArea.RIGHT -> "오른쪽 $pane 영역과 겹침"
        BlockedWindowArea.TOP -> "위쪽 $pane 영역과 겹침"
        BlockedWindowArea.BOTTOM -> "아래쪽 $pane 영역과 겹침"
        BlockedWindowArea.BOTH -> "두 $pair 영역과 겹침"
        BlockedWindowArea.OUTSIDE -> "두 $pair 영역 밖"
        BlockedWindowArea.UNDETERMINED -> "$pair 기준 위치 확인 불가"
    }
}

private fun BlockedWindowDetail.blocksSamsungSplitLayer(): Boolean =
    samsungReason == SamsungWindowBlockReason.OWNER_LOOKUP_BLOCKED_BY_LAYER ||
        samsungReason == SamsungWindowBlockReason.NOT_BEHIND_TARGETS

private fun SafetyAssessment.hasSamsungSplitLayerBlocker(): Boolean =
    issue == SafetyIssue.UNKNOWN_WINDOW && blockedWindows?.windows?.any { it.blocksSamsungSplitLayer() } == true

internal fun samsungSplitLayerRecovery(assessment: SafetyAssessment): String? {
    if (assessment.issue != SafetyIssue.UNKNOWN_WINDOW) return null
    val details = assessment.blockedWindows ?: return null
    val blockers = details.windows.filter { it.blocksSamsungSplitLayer() }
    // A display name does not identify the window or prove what covers the panes.
    val panes = blockers.flatMap { it.samsungPaneLayers }.filter { it.relation != BlockedWindowLayerRelation.BEHIND }
    val reasons = details.windows.mapNotNull { it.samsungReason }
    return when {
        details.windows.any { it.samsungOwnerVerified && it.samsungReason == SamsungWindowBlockReason.NOT_GAME_BOOSTER_HANDLE } ->
            "게임 부스터 패널을 닫고 다시 검색해 주세요. 계속되면 게임 부스터 설정에서 ‘인게임 패널 접근 위치’를 ‘알림’으로 바꿔 보세요."
        panes.any { it.reachesInterior == true && it.touchOverlap == true } ->
            "앱 안쪽까지 들어온 창의 터치 영역이 앱과 겹칩니다. 앱 위에 떠 있는 창이 보이면 닫아 주세요."
        panes.any { it.reachesInterior == true } ->
            "다른 창이 앱 안쪽까지 들어와 안전한 입력을 확인하지 못했습니다. 앱 위에 떠 있는 창이 보이면 닫아 주세요."
        SamsungWindowBlockReason.WINDOW_TOUCH_REGION_UNVERIFIED in reasons ||
            SamsungWindowBlockReason.TARGET_TOUCH_REGION_UNVERIFIED in reasons ->
            "창의 터치 영역을 확인하지 못해 연결을 중단했습니다. ‘차단 창 정보’에서 해당 창을 확인하세요."
        reasons.any { it == SamsungWindowBlockReason.OWNER_UNAVAILABLE ||
            it == SamsungWindowBlockReason.OWNER_WINDOW_MISMATCH ||
            it == SamsungWindowBlockReason.OWNER_LOOKUP_TIMEOUT ||
            it == SamsungWindowBlockReason.WINDOW_ID_UNAVAILABLE } ->
            "창의 소속을 확인하지 못해 연결을 중단했습니다. 표시된 이름만으로는 연결할 수 없습니다."
        blockers.isEmpty() -> null
        blockers.size == details.totalCount && blockers.all { it.samsungPaneLayers.isNotEmpty() } &&
            panes.all { it.reachesInterior == false && it.touchOverlap != null } && panes.any { it.touchOverlap == true } ->
            "화면 가장자리만 겹치지만 안전하게 터치할 수 있는지 확인하지 못했습니다. ‘차단 창 정보’를 확인하세요."
        else -> "앱과 다른 창의 터치 영역이 안전하게 분리됐는지 확인하지 못했습니다. ‘차단 창 정보’를 확인하세요."
    }
}

internal fun shouldRefreshPairSearch(assessment: SafetyAssessment): Boolean {
    if (assessment.diagnostics?.confirmedForeignOverlay == true ||
        assessment.diagnostics?.stage?.requiresInputCheck == true) return false
    if (assessment.mayRefreshUnresolvedSearch()) return true
    return when (assessment.issue) {
        SafetyIssue.NO_FOCUSED_TARGET -> true
        SafetyIssue.UNKNOWN_WINDOW -> assessment.hasSamsungSplitLayerBlocker()
        SafetyIssue.EXTRA_APPLICATION_WINDOWS -> when (assessment.extraAppWindows?.reason) {
            ExtraAppWindowBlockReason.FOCUS_UNVERIFIED, ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW -> true
            else -> false
        }
        else -> false
    }
}

internal fun pairFocusGuidance(assessment: SafetyAssessment): String? {
    if (assessment.issue != SafetyIssue.NO_FOCUSED_TARGET) return null
    val recovery = if (assessment.blockedWindows?.windows?.isNotEmpty() == true) {
        "다른 창에 입력 포커스가 있습니다. 캡처 도구나 다른 창이 사라진 뒤 분할 앱 한쪽을 직접 누르고 다시 검색해 주세요."
    } else {
        "분할 앱 한쪽을 직접 누른 뒤 다시 검색해 주세요."
    }
    return "Android가 두 분할 앱 중 입력을 받을 창을 확인하지 못했습니다. $recovery"
}

internal fun extraAppWindowGuidance(assessment: SafetyAssessment): String? {
    if (assessment.issue != SafetyIssue.EXTRA_APPLICATION_WINDOWS) return null
    return when (assessment.extraAppWindows?.reason) {
        ExtraAppWindowBlockReason.WINDOW_IDENTITY_UNVERIFIED -> if (assessment.diagnostics?.timedOut == true) {
            "창 정보를 확인하는 중 검사 시간이 초과되었습니다. 화면이 안정되면 다시 검색해 주세요."
        } else "앱 창을 구분하는 데 필요한 정보를 확인하지 못했습니다."
        ExtraAppWindowBlockReason.FOCUS_UNVERIFIED ->
            "입력을 받는 창을 하나로 확인하지 못했습니다. 분할 앱 한쪽을 직접 누른 뒤 다시 검색해 주세요."
        ExtraAppWindowBlockReason.NO_SPLIT_CANDIDATE -> "창 배치에서 분할 화면을 확인하지 못했습니다."
        ExtraAppWindowBlockReason.MULTIPLE_SPLIT_CANDIDATES ->
            "분할 화면으로 보이는 창 조합이 여러 개여서 연결할 두 창을 정할 수 없습니다."
        ExtraAppWindowBlockReason.FOCUSED_WINDOW_OUTSIDE_PAIR ->
            "입력을 받는 창이 분할 후보에 포함되지 않습니다. 그 창을 벗어난 뒤 분할 앱 한쪽을 직접 누르고 다시 검색해 주세요."
        ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW ->
            "분할 후보에 없는 앱의 창이 있어 연결을 차단했습니다. " +
                "표시된 차단 창을 닫고 다시 검색해 주세요. 창이 보이지 않으면 분할 화면을 다시 구성해 주세요."
        ExtraAppWindowBlockReason.AUXILIARY_TOUCH_REGION_UNVERIFIED ->
            "추가 창의 영향을 판단하는 데 필요한 터치 영역 정보가 부족합니다."
        ExtraAppWindowBlockReason.AUXILIARY_NOT_BEHIND_PANES ->
            "추가 창이 분할 후보와 겹치고 창 순서가 같거나 더 앞에 있습니다. " +
                "팝업이 보이면 닫고 다시 검색해 주세요."
        ExtraAppWindowBlockReason.AUXILIARY_TOUCH_AREA_EXPOSED ->
            "분할 후보 안에 뒤쪽 추가 창의 터치 영역이 일부 남아 있습니다."
        null -> WindowSafetyPolicy.message(assessment.issue)
    }
}

internal fun samsungTouchLabel(window: BlockedWindowDetail): String? {
    if (window.samsungPaneLayers.isEmpty()) return null
    val owner = when {
        window.samsungOwnerVerified -> "소속 검증됨"
        window.packageName != null -> "표시용 이름만 확인"
        else -> "소속 미확인"
    }
    return window.samsungPaneLayers.joinToString("\n", prefix = "$owner\n") { pane ->
        val overlap = when (pane.touchOverlap) {
            true -> "터치 영역 겹침"
            false -> "터치 영역 분리"
            null -> "터치 영역 미확인"
        }
        val extent = when (pane.reachesInterior) {
            true -> "안쪽까지"
            false -> "가장자리만"
            null -> "범위 미확인"
        }
        "${pane.area.appLabel() ?: "분할 앱"} · $overlap · $extent"
    }
}

internal fun samsungPaneOrderLabel(panes: List<SamsungPaneLayer>): String? {
    val labels = panes.mapNotNull { (area, relation) ->
        val app = area.appLabel() ?: return@mapNotNull null
        when (relation) {
            BlockedWindowLayerRelation.BEHIND -> "${app}보다 뒤"
            BlockedWindowLayerRelation.EQUAL -> "${app}과 같은 순서"
            BlockedWindowLayerRelation.AHEAD -> "${app}보다 앞"
        }
    }
    return labels.takeIf { it.isNotEmpty() }?.joinToString(" · ", prefix = "겹친 앱 기준 · ")
}

private fun SamsungWindowBlockReason.message(): String = when (this) {
    SamsungWindowBlockReason.UNCLASSIFIED_TYPE_UNSUPPORTED -> "이 창 유형은 삼성 배경 창으로 확인할 수 없습니다."
    SamsungWindowBlockReason.DISPLAY_UNSUPPORTED -> "이 창이 기본 화면에 있지 않습니다."
    SamsungWindowBlockReason.WINDOW_ID_UNAVAILABLE -> "Android에서 유효한 창 ID를 받지 못했습니다."
    SamsungWindowBlockReason.FOCUSED -> "이 창에 입력 포커스가 있어 배경 창으로 처리할 수 없습니다."
    SamsungWindowBlockReason.PICTURE_IN_PICTURE -> "이 창이 작은 동영상 창(PiP)으로 열려 있습니다."
    SamsungWindowBlockReason.WINDOW_TOUCH_REGION_UNVERIFIED -> "이 창의 실제 터치 가능 영역을 확인하지 못했습니다."
    SamsungWindowBlockReason.OWNER_LOOKUP_TIMEOUT -> "검사 시간이 끝나 이 창의 소속을 확인하지 못했습니다."
    SamsungWindowBlockReason.OWNER_LOOKUP_SKIPPED_BEHIND_WINDOW ->
        "다른 앱 창 뒤에 있거나 그 영역 밖으로 보고되어 소속 확인을 생략했습니다. 두 분할 앱 기준으로는 안전 여부를 확인하지 못했습니다."
    SamsungWindowBlockReason.OWNER_LOOKUP_BLOCKED_BY_LAYER ->
        "창의 위치와 순서를 검사하는 단계에서 소속 확인을 보류했습니다."
    SamsungWindowBlockReason.NOT_BEHIND_TARGETS ->
        "분할 앱과 같은 순서에 있거나 그 앞에 있어 안전한 입력 영역을 확인하지 못했습니다."
    SamsungWindowBlockReason.OWNER_UNAVAILABLE -> "안전 검사에서 이 창의 소속 정보를 받지 못했습니다."
    SamsungWindowBlockReason.OWNER_WINDOW_MISMATCH -> "소속 조회에서 다른 창의 정보가 돌아와 이 창을 확인하지 못했습니다."
    SamsungWindowBlockReason.OWNER_NOT_RECOGNIZED -> "삼성 홈, 측면 제스처 또는 게임 부스터 소속으로 확인되지 않았습니다."
    SamsungWindowBlockReason.NOT_GAME_BOOSTER_HANDLE -> "게임 부스터 창을 가장자리의 작은 바로가기 바 하나로 확인할 수 없습니다."
    SamsungWindowBlockReason.TARGET_CONFIGURATION_UNVERIFIED -> "같은 화면에 있는 분할 앱 두 개를 확인하지 못했습니다."
    SamsungWindowBlockReason.TARGET_TOUCH_REGION_UNVERIFIED -> "분할 앱 한쪽 이상에서 실제 터치 가능 영역을 확인하지 못했습니다."
    SamsungWindowBlockReason.NOT_OUTER_GESTURE_STRIP -> "이 창이 화면 가장자리의 좁은 측면 제스처 영역에 들어오지 않습니다."
}

private fun WindowControlBlockReason.message(): String = when (this) {
    WindowControlBlockReason.CONTROL_REGION -> "조절창의 터치 영역을 확인하지 못했습니다."
    WindowControlBlockReason.APP_REGION -> "앱의 터치 영역을 확인하지 못했습니다."
    WindowControlBlockReason.FOCUSED -> "조절창이 입력을 받고 있습니다."
    WindowControlBlockReason.PICTURE_IN_PICTURE -> "작은 동영상 창의 조절 메뉴가 열려 있습니다."
    WindowControlBlockReason.EQUAL_LAYER -> "조절창과 앱 중 어느 쪽이 앞에 있는지 확인하지 못했습니다."
    WindowControlBlockReason.EXPOSED_BEHIND -> "앱 뒤에 있는 조절창의 일부가 노출돼 있습니다."
    WindowControlBlockReason.IDENTITY -> "조절창을 다른 창과 구분하지 못했습니다."
    WindowControlBlockReason.NO_INTERIOR -> "앱 안쪽에 안전하게 누를 수 있는 영역이 없습니다."
    WindowControlBlockReason.INTERIOR -> "조절창이 앱 안쪽까지 덮고 있습니다."
    WindowControlBlockReason.NOT_EDGE_HANDLE -> "가장자리 조절 영역의 크기나 모양을 확인해 주세요."
}

internal fun blockedWindowDiagnostic(window: BlockedWindowDetail, issue: SafetyIssue): String? = when {
    window.caption != null && window.controlReason != null ->
        "${window.controlReason.message()}\n${window.caption.reasonText()}"
    window.controlReason != null -> window.controlReason.message()
    window.focusedOutsidePair -> "차단 창 · 분할 후보 밖에서 입력을 받고 있음"
    issue == SafetyIssue.NO_FOCUSED_TARGET -> "분할 대상 외 창에 입력 포커스"
    window.unrelatedAppWindow && window.overlaps.isNotEmpty() -> "차단 창 · 분할 후보에 없는 앱"
    window.unrelatedAppWindow && window.atOrAboveSplitPane -> "차단 창 · 분할 후보와 창 순서가 같거나 앞에 있음"
    window.unrelatedAppWindow -> "차단 창 · 다른 앱의 창"
    else -> null
}

private fun BlockedWindowDetail.ownerLabel(appLabel: (String) -> String): String {
    val pkg = packageName?.takeIf(String::isNotBlank) ?: return "소속 앱 확인 불가"
    return if ((samsungReason != null || platformType == -1) && !samsungOwnerVerified) {
        "${appLabel(pkg)} · 표시용 이름만 확인"
    } else appLabel(pkg)
}

internal fun blockedWindowSummary(assessment: SafetyAssessment, appLabel: (String) -> String): String {
    val details = assessment.blockedWindows ?: return ""
    val first = details.windows.firstOrNull() ?: return ""
    if (assessment.issue == SafetyIssue.EXTRA_APPLICATION_WINDOWS) {
        val counts = details.windows.groupingBy { it.packageName?.takeIf(String::isNotBlank) }.eachCount()
        val blockedCounts = details.windows.filter { it.unrelatedAppWindow }
            .groupingBy { it.packageName?.takeIf(String::isNotBlank) }.eachCount()
        val labels = counts.keys.filterNotNull().associateWith(appLabel)
        val partial = details.windows.size < details.totalCount
        val heading = if (partial) {
            "앱별 창 개수 (전체 ${details.totalCount}개 중 ${details.windows.size}개 기준)"
        } else "앱별 창 개수"
        val ordered = counts.entries.sortedWith(compareByDescending<Map.Entry<String?, Int>> { it.value }.thenBy { it.key })
        return buildString {
            appendLine(heading)
            for ((pkg, count) in ordered) {
                val label = labels[pkg] ?: "소속 앱 확인 불가"
                val name = if (pkg != null && labels.values.count { it == label } > 1) "$label ($pkg)" else label
                val blockage = blockedCounts[pkg]?.let { " · 차단 ${it}개" }.orEmpty()
                appendLine("$name ${count}개$blockage")
            }
            if (details.windows.all { it.area == BlockedWindowArea.UNDETERMINED }) {
                append(windowPositionLabel(BlockedWindowArea.UNDETERMINED, candidate = true))
            }
        }.trimEnd()
    }
    val type = windowTypeLabel(first.platformType) ?: first.platformType?.let { "미분류 창 ($it)" } ?: "창 유형 확인 불가"
    val more = if (details.totalCount > 1) " 외 ${details.totalCount - 1}개" else ""
    first.controlReason?.let {
        return "$type$more · ${windowPositionLabel(first.area)}\n${first.caption?.reasonText() ?: it.message()}"
    }
    val owner = first.ownerLabel(appLabel)
    val explanation = first.samsungReason?.message()
        ?: blockedWindowDiagnostic(first, assessment.issue)
        ?: windowPositionLabel(first.area)
    return "$type · $owner$more\n$explanation"
}

// Touch tracking uses verified geometry until the service invalidates the session.
internal class CalibrationDragPreview(
    private val isCurrent: () -> Boolean,
    private val verifyLayout: () -> Boolean,
) {
    private var verifiedTracking: Boolean? = null

    fun startTracking() {
        verifiedTracking = isCurrent() && verifyLayout()
    }

    fun stopTracking() {
        verifiedTracking = null
    }

    // A keyboard or accessibility adjustment does not start touch tracking.
    fun allowUpdate(): Boolean = isCurrent() && (verifiedTracking ?: verifyLayout())
}

/**
 * Only the small controller, calibration markers and menus receive overlay input.
 * Window focus stays with the underlying independent test applications.
 */
internal class ThumbOverlayController(
    private val context: Context,
    private val pairProvider: () -> SafetyAssessment,
    private val sideProvider: () -> TouchSide,
    private val runningProvider: () -> Boolean,
    private val connectedPairProvider: () -> WindowPair?,
    private val stateProvider: () -> ThumbUiState,
    private val calibrationProvider: (WindowPair, TouchSide) -> CalibrationOffset,
    private val calibrationSavedProvider: (WindowPair, TouchSide) -> Boolean,
    private val onRunRequest: (Boolean) -> SafetyIssue,
    private val onCheckMenuRemoval: () -> Boolean,
    private val candidateProvider: (refreshWindows: Boolean, active: () -> Boolean, done: (SafetyAssessment) -> Unit) -> Unit,
    private val failureAssessmentProvider: (SafetyIssue) -> SafetyAssessment,
    private val onDirectionSelected: () -> SafetyIssue,
    private val onConnectApps: (TouchSide, AppPairApproval, () -> Boolean, (SafetyIssue) -> Unit) -> Unit,
    private val onCalibrationStart: () -> SafetyIssue,
    private val onCalibrationSaved: (WindowPair, TouchSide, CalibrationOffset) -> Boolean,
    private val onCalibrationReset: (WindowPair, TouchSide) -> Boolean,
    private val onMenuVisibilityChanged: (Boolean) -> Unit,
    private val onCalibrationDismissed: (allowRetry: Boolean) -> Boolean,
) {
    private data class Marker(
        val view: TextView,
        val layout: WindowManager.LayoutParams,
    )

    private data class GuideSegment(
        val view: View,
        val layout: WindowManager.LayoutParams,
    )

    private class CalibrationSession(
        val pair: WindowPair,
        val side: TouchSide,
        val insetPx: Float,
    )

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val appearanceSettings = AppearanceSettings(context)
    private val palette: UiPalette get() = UiPalette(context)
    private val displayHandler = Handler(Looper.getMainLooper())
    private val pairSearch = PairSearch()
    val isReadingPair: Boolean get() = pairSearch.pending
    private var delayedSearch: Runnable? = null
    private var pendingPairConfirmation: Runnable? = null
    private var pendingRunRequest: Runnable? = null
    private var pendingCalibrationExit: Runnable? = null
    private var menuStateLabel: TextView? = null
    private var menuControls: LinearLayout? = null
    private var menuDragHint: TextView? = null
    private val menuActions = ThumbMenuActions()
    private val displayTick = object : Runnable {
        override fun run() {
            if (thumb == null) return
            updateThumbState()
            displayHandler.postDelayed(this, 250L)
        }
    }
    private val guidePrefs = context.getSharedPreferences("thumb_guide_v1", Context.MODE_PRIVATE)
    private var thumb: Marker? = null
    private var thumbWasMoved = false
    private var displayedOrientation: SplitOrientation? = null
    private var menu: View? = null
    private var red: Marker? = null
    private var white: Marker? = null
    private var calibrationSession: CalibrationSession? = null
    private val calibrating: Boolean get() = calibrationSession != null
    private var draftOffset = CalibrationOffset.ZERO
    private var guideAxis = GuideAxis.VERTICAL
    private var guidePercent = CalibrationGuide.DEFAULT_PERCENT
    private val guideSegments = mutableListOf<GuideSegment>()

    val isCalibrating: Boolean get() = calibrating
    val isClosingCalibration: Boolean get() = pendingCalibrationExit != null
    val isMenuOpen: Boolean get() = menu != null
    val isStartPending: Boolean get() = pendingRunRequest != null

    fun attachedWindows(): List<AttachedOverlay> =
        (listOfNotNull(thumb?.view, menu, red?.view, white?.view) + guideSegments.map { it.view })
            .mapNotNull { it.attachedOverlay(context.packageName) }

    fun show(pair: WindowPair?): Boolean {
        if (thumb != null) return true
        displayedOrientation = pair?.orientation
        val appearance = appearanceSettings.get()
        val bounds = safeWindowBounds()
        val size = dp(appearance.thumbSizeDp)
        val (x, y) = defaultThumbPosition(bounds, size, pair?.left?.bounds, pair?.right?.bounds, sideProvider())
        val view = circle("◎", appearance.thumbColor,
            AppearanceRules.readableTextColor(appearance.thumbColor),
            size, Color.WHITE)
        view.alpha = appearance.thumbOpacityPercent / 100f
        view.contentDescription = "DualTouch 플로팅 버튼. 누르면 메뉴가 열립니다."
        val layout = params(size, size, x, y)
        configureDrag(view, layout, onMove = { nextX, nextY ->
            if (calibrating) return@configureDrag
            if (pairSearch.pending || pendingPairConfirmation != null || pendingRunRequest != null) {
                cancelPairSearch()
                cancelPairConfirmation()
                cancelRunRequest()
                closeMenu(notifyVisibility = false)
                onMenuVisibilityChanged(false)
            }
            val screen = safeWindowBounds()
            val (x, y) = clampThumbPosition(screen, layout.width, nextX, nextY)
            if (layout.x != x || layout.y != y) {
                thumbWasMoved = true
                move(Marker(view, layout), x, y)
            }
        }, onTap = { toggleMenu() })
        return try {
            windowManager.addView(view, layout)
            thumb = Marker(view, layout)
            view.maxLines = 2
            view.includeFontPadding = false
            view.setPadding(dp(4), 0, dp(4), 0)
            val maxTextPx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 18f, context.resources.displayMetrics).toInt()
            view.setAutoSizeTextTypeUniformWithConfiguration(dp(8), maxTextPx, 1, TypedValue.COMPLEX_UNIT_PX)
            displayHandler.removeCallbacks(displayTick)
            displayTick.run()
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    private var inputHint: ThumbUiState? = null
    private val clearHint = Runnable {
        inputHint = null
        updateThumbState()
    }

    fun showInputHint(label: String, detail: String) {
        displayHandler.removeCallbacks(clearHint)
        inputHint = ThumbUiState(label, detail)
        updateThumbState()
        displayHandler.postDelayed(clearHint, 1200)
    }

    fun updateThumbState() {
        val state = when {
            pairSearch.approving -> ThumbUiState("확인", "연결 승인 확인 중 · 누르면 취소")
            pairSearch.pending -> ThumbUiState("검색", "두 앱 확인 중")
            isStartPending -> ThumbUiState("준비 중", "입력 준비 중 · 누르면 취소")
            else -> stateProvider()
        }
        val running = runningProvider()
        if (!running || menu != null || state.label == "처리 중" || state.recovery != null) inputHint = null
        val shown = inputHint ?: state
        thumb?.view?.let { view ->
            if (view.text.toString() != shown.label) {
                val multiline = '\n' in shown.label
                view.setPadding(dp(if (multiline) 8 else 4), 0, dp(if (multiline) 8 else 4), 0)
                view.text = shown.label
            }
            val action = when {
                calibrating -> "영점 편집 중에는 메뉴가 잠깁니다."
                pairSearch.pending || isStartPending -> ""
                running -> "누르면 메뉴를 엽니다."
                else -> "누르면 메뉴를 엽니다. 끌어서 옮길 수 있습니다."
            }
            val description = "DualTouch 플로팅 버튼. ${shown.description.trimEnd('.')}. $action".trimEnd()
            if (view.contentDescription?.toString() != description) view.contentDescription = description
        }
        menuStateLabel?.let { label ->
            if (label.text.toString() != state.description) {
                val colors = palette
                val ready = state.label == "대기" && state.description.startsWith("연결됨")
                val tone = when {
                    ready -> colors.success
                    state.label == "오류" -> colors.danger
                    state.label == "연결" || state.recovery != null -> colors.warning
                    else -> colors.text
                }
                label.text = state.description
                label.setTextColor(tone)
                label.background = UiKit.rounded(context, colors.tint(tone), 14)
                val icon = when {
                    ready -> LineIcon.CHECK_BADGE
                    tone == colors.danger || tone == colors.warning -> LineIcon.WARNING_BADGE
                    else -> null
                }
                label.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    icon?.let { UiKit.icon(context, it, tone, 16) },
                    null, null, null
                )
            }
        }
        menuControls?.let { renderMenuControls(it, menuState(state.recovery)) }
        menuDragHint?.let { hint ->
            hint.visibility = if (state.recovery != InputRecovery.ACCESSIBILITY_SETTINGS) {
                View.VISIBLE
            } else View.GONE
        }
    }

    fun updateAppearance() {
        val appearance = appearanceSettings.get()
        thumb?.let {
            updateMarkerAppearance(it, appearance.thumbSizeDp,
                appearance.thumbColor, appearance.thumbOpacityPercent, "◎")
        }
        red?.let {
            updateMarkerAppearance(it, appearance.markerSizeDp,
                appearance.directColor, appearance.markerOpacityPercent, "직접")
        }
        white?.let {
            updateMarkerAppearance(it, appearance.markerSizeDp,
                appearance.automaticColor, appearance.markerOpacityPercent, "자동")
        }
    }

    private fun updateMarkerAppearance(
        marker: Marker,
        sizeDp: Int,
        fill: Int,
        opacityPercent: Int,
        label: String,
    ) {
        val size = dp(sizeDp)
        val oldX = marker.layout.x + marker.layout.width / 2
        val oldY = marker.layout.y + marker.layout.height / 2
        marker.layout.width = size
        marker.layout.height = size
        val safe = safeWindowBounds()
        marker.layout.x = (oldX - size / 2).coerceIn(
            safe.left, (safe.right - size).coerceAtLeast(safe.left))
        marker.layout.y = (oldY - size / 2).coerceIn(
            safe.top, (safe.bottom - size).coerceAtLeast(safe.top))
        marker.view.minWidth = size
        marker.view.minHeight = size
        marker.view.setTextColor(AppearanceRules.readableTextColor(fill))
        marker.view.alpha = opacityPercent / 100f
        marker.view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            setStroke(dp(2), if (fill == Color.WHITE) Color.DKGRAY else Color.WHITE)
        }
        if (label != "◎") marker.view.textSize = 12f
        try {
            windowManager.updateViewLayout(marker.view, marker.layout)
        } catch (_: RuntimeException) {
            // The service may stop while a setting is being changed.
        }
    }

    fun isControlAt(x: Float, y: Float) = controlBounds()?.contains(x, y) == true

    fun controlBounds(): com.hebi.dualtouch.core.ScreenRect? {
        val view = thumb?.view?.takeIf { it.visibility == View.VISIBLE } ?: return null
        val position = IntArray(2)
        view.getLocationOnScreen(position)
        return com.hebi.dualtouch.core.ScreenRect(position[0], position[1],
            position[0] + view.width, position[1] + view.height)
    }

    /** Used when the event is intercepted before the overlay gets an ACTION_UP. */
    fun openMenuFromCapturedTouch() {
        if (!calibrating) openMenu()
    }

    fun updateSourceSide(pair: WindowPair?) {
        displayedOrientation = pair?.orientation
        positionThumb(pair?.left?.bounds, pair?.right?.bounds, sideProvider())
    }

    private fun positionThumb(first: ScreenRect?, second: ScreenRect?, side: TouchSide) {
        val marker = thumb ?: return
        val safe = safeWindowBounds()
        val size = marker.layout.width
        val (x, y) = if (thumbWasMoved) {
            clampThumbPosition(safe, size, marker.layout.x, marker.layout.y)
        } else {
            defaultThumbPosition(safe, size, first, second, side)
        }
        if (x != marker.layout.x || y != marker.layout.y) move(marker, x, y)
    }

    private fun defaultThumbPosition(
        safe: Rect,
        size: Int,
        first: ScreenRect?,
        second: ScreenRect?,
        side: TouchSide,
    ): Pair<Int, Int> {
        val (x, y) = when {
            first == null || second == null -> safe.left + dp(24) to safe.top + dp(150)
            first.bottom <= second.top -> {
                val top = maxOf(second.top, safe.top)
                val bottom = minOf(second.bottom, safe.bottom)
                // Leave room for controls and headers near the pane's top edge.
                val centerY = top + (bottom - top) * 3 / 5
                minOf(second.right, safe.right) - size - dp(12) to
                    centerY - size / 2
            }
            side == TouchSide.LEFT -> first.left + dp(12) to first.top + dp(108)
            else -> second.right - size - dp(12) to second.top + dp(108)
        }
        return clampThumbPosition(safe, size, x, y)
    }

    private fun clampThumbPosition(safe: Rect, size: Int, x: Int, y: Int): Pair<Int, Int> =
        x.coerceIn(safe.left, (safe.right - size).coerceAtLeast(safe.left)) to
            y.coerceIn(safe.top, (safe.bottom - size).coerceAtLeast(safe.top))

    fun cancelCalibration() {
        if (calibrating) endCalibration()
    }

    fun hide() {
        displayHandler.removeCallbacks(clearHint)
        inputHint = null
        cancelCalibrationExit()
        cancelPairSearch()
        cancelPairConfirmation()
        cancelRunRequest()
        displayHandler.removeCallbacks(displayTick)
        calibrationSession = null
        clearCalibration()
        closeMenu()
        thumb?.let { safeRemove(it.view) }
        thumb = null
        thumbWasMoved = false
    }

    private fun toggleMenu() {
        if (calibrating || isClosingCalibration) return
        if (menu == null) openMenu() else closeMenu()
    }

    private fun openMenu(runFailure: PairFailureNotice? = null) {
        if (menu != null || calibrating) return
        cancelCalibrationExit()
        cancelPairSearch()
        cancelPairConfirmation()
        cancelRunRequest()
        onMenuVisibilityChanged(true)
        if (thumb == null) return
        val column = panel()
        if (runFailure != null) {
            UiKit.add(column, UiKit.text(context, palette, runFailure.label, 14f, bold = true))
        }
        menuStateLabel = TextView(context).apply {
            textSize = 13f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            compoundDrawablePadding = dp(5)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }.also { column.addView(it, LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT) }
        menuControls = UiKit.column(context).also { UiKit.add(column, it, topDp = 4) }
        menuDragHint = UiKit.text(context, palette,
            "탭과 드래그는 손을 떼면 두 창에 함께 보냅니다.",
            13f, secondary = true).also { UiKit.add(column, it, topDp = 8) }
        if (runFailure != null) addWindowFeedback(column, runFailure, runFailure)
        updateThumbState()

        if (!showMenuBesideThumb(column, 280, keepThumbVisible = true)) {
            clearMainMenu()
            onMenuVisibilityChanged(false)
        }
    }

    private fun menuState(
        recovery: InputRecovery? = stateProvider().recovery,
        running: Boolean = runningProvider(),
    ) = ThumbMenuState(
        pair = connectedPairProvider(),
        side = sideProvider(),
        orientation = displayedOrientation,
        running = running,
        recovery = recovery,
        searching = pairSearch.pending,
        durationSeconds = if (running) 0 else appearanceSettings.runDurationSeconds,
    )

    private fun renderMenuControls(column: LinearLayout, shown: ThumbMenuState) {
        if (!menuActions.show(shown)) return
        // Replace the buttons so an ACTION_UP queued for Stop cannot click a newly enabled Start.
        column.removeAllViews()
        fun accept(): Boolean {
            if (menu != null && !calibrating && menuActions.consume(shown, menuState())) return true
            updateThumbState()
            return false
        }
        val primary = addButton(column, shown.label, primary = true) {
            if (!accept()) return@addButton
            when (shown.action) {
                ThumbMenuAction.CONNECT -> openPairSelection()
                ThumbMenuAction.START -> requestRunAfterMenuRemoval(shown)
                ThumbMenuAction.STOP -> stopFromMenu { updateThumbState() }
                ThumbMenuAction.SETTINGS -> {
                    closeMenu()
                    openInputRecoverySettings()
                }
                ThumbMenuAction.WAIT, ThumbMenuAction.SEARCHING -> Unit
            }
        }
        primary.isEnabled = shown.enabled
        if (shown.action == ThumbMenuAction.STOP) UiKit.styleAction(primary, palette, primary = true, danger = true)
        if (shown.action == ThumbMenuAction.START || shown.action == ThumbMenuAction.CONNECT) {
            val duration = shown.durationSeconds
            val time = RunDurations.menuLabel(duration)
            UiKit.add(column, UiKit.text(context, palette,
                if (duration == 0) time else "$time 후 자동 중지", 13f, secondary = true), topDp = 6)
        }
        shown.direction?.let { direction ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(UiKit.text(context, palette, direction, 14f, bold = true),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val change = UiKit.action(context, palette, "변경", primary = false).apply {
                minWidth = dp(56)
                setPadding(dp(8), paddingTop, dp(8), paddingBottom)
                setOnClickListener {
                    if (!accept()) return@setOnClickListener
                    if (shown.running) stopFromMenu { openPairSelection() } else openPairSelection()
                }
            }
            row.addView(change, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) })
            UiKit.add(column, row, topDp = 6)
        }
        addButton(column, "영점 조절") {
            if (accept()) beginCalibration()
        }.isEnabled = shown.direction != null
    }

    private fun stopFromMenu(onStopped: () -> Unit) {
        when (val issue = onRunRequest(false)) {
            SafetyIssue.NONE -> onStopped()
            else -> showRequestFailure(PairFailureNotice("중지 실패", failureAssessmentProvider(issue)))
        }
    }

    private fun clearMainMenu() {
        menuStateLabel = null
        menuControls = null
        menuDragHint = null
        menuActions.clear()
    }

    private fun openInputRecoverySettings() {
        try {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "시스템 설정에서 DualTouch 접근성 서비스를 확인해 주세요.", Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(context, "시스템 설정에서 DualTouch 접근성 서비스를 확인해 주세요.", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Display packages captured from the two currently visible app windows.
     * The user must explicitly approve the current pair AND the input direction.
     */
    private fun openPairSelection(previous: PairFailureNotice? = null, refreshWindows: Boolean = false) {
        if (pairSearch.pending || calibrating || pendingRunRequest != null) return
        cancelCalibrationExit()
        cancelPairSearch()
        cancelPairConfirmation()
        cancelRunRequest()
        // Keep the existing window attached while reading. Dismissing it can briefly
        // leave an ownerless window in the framework snapshot. Input stays paused.
        onMenuVisibilityChanged(true)
        val selectedThumb = thumb ?: return
        // Remove stale approval actions and failure text without detaching the window.
        if (refreshWindows) (menu as? ScrollView)?.let { host ->
            val loading = panel()
            UiKit.add(loading, UiKit.text(context, palette, "두 앱 확인 중", 15f, bold = true))
            addButton(loading, "닫기") { closeMenu() }
            host.removeAllViews()
            host.addView(loading)
            host.scrollTo(0, 0)
        }
        fun search(refresh: Boolean, allowOneRefresh: Boolean) {
            val ticket = pairSearch.begin()
            updateThumbState()
            candidateProvider(refresh, { pairSearch.isCurrent(ticket) }) { result ->
                if (pairSearch.accept(ticket) && thumb === selectedThumb && !calibrating) {
                    closeMenu(notifyVisibility = false)
                    if (allowOneRefresh && shouldRefreshPairSearch(result)) {
                        val delay = pairSearch.begin()
                        delayedSearch = Runnable {
                            delayedSearch = null
                            if (pairSearch.accept(delay) && thumb === selectedThumb && menu == null && !calibrating) {
                                search(refresh = true, allowOneRefresh = false)
                            }
                        }.also { displayHandler.postDelayed(it, MENU_SETTLE_MS) }
                    } else {
                        updateThumbState()
                        showPairSelection(result, previous)
                    }
                }
            }
        }
        search(refreshWindows, allowOneRefresh = true)
    }

    private fun cancelPairSearch() {
        pairSearch.cancel()
        delayedSearch?.let { displayHandler.removeCallbacks(it) }
        delayedSearch = null
    }

    private fun showRequestFailure(failure: PairFailureNotice) {
        val selectedThumb = thumb ?: return
        onMenuVisibilityChanged(true)
        closeMenu(notifyVisibility = false)
        if (thumb === selectedThumb) showPairSelection(failure.assessment, failure)
    }

    private fun showPairSelection(snapshot: SafetyAssessment, previous: PairFailureNotice?) {
        val column = panel()
        val pair = snapshot.pair
        val title = TextView(context).apply {
            text = "현재 분할 앱 연결"
            isAccessibilityHeading = true
            textSize = 18f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(palette.text)
            setPadding(dp(2), dp(4), dp(2), dp(8))
        }
        column.addView(title)
        // A successful re-search must put the new choices ahead of old failure details.
        val notices = pairFailureNotices(snapshot, previous)
        fun addNotices() = notices.forEach { notice ->
            val warning = UiKit.column(context, 9).apply {
                background = UiKit.rounded(context, palette.tint(palette.warning), 12)
            }
            UiKit.add(warning, UiKit.text(context, palette, notice.label, 14f, bold = true).apply {
                isAccessibilityHeading = true
                setTextColor(palette.warning)
                compoundDrawablePadding = dp(5)
                setCompoundDrawablesRelativeWithIntrinsicBounds(
                    UiKit.icon(context, LineIcon.WARNING_BADGE, palette.warning, 16), null, null, null)
            })
            UiKit.add(warning, UiKit.text(context, palette, failureGuidance(notice.assessment), 13f), topDp = 4)
            UiKit.add(column, warning, topDp = 4)
            addWindowFeedback(column, notice, previous)
        }
        if (!snapshot.allowed) addNotices()
        if (snapshot.allowed && pair != null) {
            displayedOrientation = pair.orientation
            val approval = AppPairApproval.fromPair(pair)
            val firstName = appDisplayLabel(context, pair.left.packageName)
            val secondName = appDisplayLabel(context, pair.right.packageName)
            val firstLabel = if (pair.orientation == SplitOrientation.HORIZONTAL) "왼쪽" else "위쪽"
            val secondLabel = if (pair.orientation == SplitOrientation.HORIZONTAL) "오른쪽" else "아래쪽"
            val instruction = if (previous == null) "두 앱의 위치와 방향을 확인하세요. 연결 후 메뉴에서 직접 실행할 수 있습니다."
                else "두 앱을 다시 찾았습니다. 위치와 방향을 확인하고 다시 승인해 주세요."
            column.addView(UiKit.text(context, palette, instruction, 13f, secondary = true).apply {
                setPadding(dp(2), 0, dp(2), dp(8))
            })
            val identities = UiKit.card(context, palette, padding = 0)
            UiKit.add(identities, appIdentityRow(context, palette, firstLabel, pair.left.packageName, firstName, pair.orientation))
            identities.addView(View(context).apply { setBackgroundColor(palette.line) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))
            UiKit.add(identities, appIdentityRow(context, palette, secondLabel, pair.right.packageName, secondName, pair.orientation))
            UiKit.add(column, identities, bottomDp = 4)
            if (firstName == pair.left.packageName || secondName == pair.right.packageName) {
                UiKit.add(column, UiKit.text(context, palette,
                    "앱 이름이 보이지 않으면 실제 분할 화면의 $firstLabel·$secondLabel 위치와 대조해 주세요.",
                    12f, secondary = true), bottomDp = 4)
            }
            for (side in listOf(TouchSide.LEFT, TouchSide.RIGHT)) {
                addButton(column, pair.orientation.directionLabel(side)) { confirmPair(side, approval) }
            }
            addNotices()
        }
        if (snapshot.issue == SafetyIssue.INPUT_RECOVERY_REQUIRED || snapshot.issue == SafetyIssue.CAPTURE_UNAVAILABLE ||
            snapshot.issue == SafetyIssue.TOUCH_EXPLORATION_ENABLED) {
            addButton(column, "시스템 접근성 설정") {
                closeMenu()
                openInputRecoverySettings()
            }
            addButton(column, "닫기") { closeMenu() }
        } else if (snapshot.issue == SafetyIssue.INPUT_FINISHING) {
            addButton(column, "닫기") { closeMenu() }
        } else {
            addPairSearchActions(column, previous)
        }
        if (!showMenuBesideThumb(column, 316)) {
            onMenuVisibilityChanged(false)
        }
    }

    private fun failureGuidance(assessment: SafetyAssessment): String {
        pairFocusGuidance(assessment)?.let { return it }
        samsungSplitLayerRecovery(assessment)?.let { return it }
        extraAppWindowGuidance(assessment)?.let { guidance ->
            val details = assessment.extraAppWindows ?: return guidance
            return "Android가 앱 창 ${details.reportedWindowCount}개를 보고했습니다. " +
                "확인된 앱 ${details.knownAppCount}개 · 소속 미확인 창 ${details.unidentifiedWindowCount}개\n" +
                guidance
        }
        return when (assessment.issue) {
            SafetyIssue.INPUT_INSPECTION_TIMEOUT -> "창과 입력 포커스 확인 시간이 초과되었습니다. 두 앱이 열린 뒤 다시 검색해 주세요."
            SafetyIssue.INPUT_INSPECTION_INCOMPLETE -> "창이나 입력 포커스를 확인할 수 없습니다. 두 앱을 다시 열고 검색해 주세요."
            SafetyIssue.PAIR_CHANGED -> "앱이나 분할 위치가 바뀌었습니다. 두 앱이 보이도록 맞춘 뒤 다시 검색하고 방향을 확인해 주세요."
            SafetyIssue.ACCESSIBILITY_OVERLAY -> overlayGuidance(assessment)
            SafetyIssue.COVERED_BY_SYSTEM -> "시스템 창이 앱을 덮고 있습니다. 알림창이나 시스템 팝업을 닫고 다시 검색해 주세요."
            SafetyIssue.UNKNOWN_WINDOW -> if (assessment.blockedWindows?.windows?.any { it.samsungReason != null } == true) {
                "창의 안전 여부를 확인하지 못해 연결을 중단했습니다. ‘차단 창 정보’에서 사유를 확인하세요."
            } else {
                "종류를 확인할 수 없는 창이 있습니다. 두 앱 위에 떠 있는 창을 닫고 다시 검색해 주세요."
            }
            SafetyIssue.SENSITIVE_INPUT -> "비밀번호나 활성 입력 칸이 있습니다. 입력을 마치고 민감한 화면을 벗어난 뒤 다시 검색해 주세요."
            SafetyIssue.PROTECTED_APP -> "시스템·보안·금융 앱은 연결할 수 없습니다. 다른 앱을 분할 화면에 열고 다시 검색해 주세요."
            SafetyIssue.TAP_OBSTRUCTED -> "터치 위치가 가려졌거나 앱의 입력 영역을 벗어났습니다. 가리는 창을 닫고 앱 안쪽에서 다시 시도해 주세요."
            else -> WindowSafetyPolicy.message(assessment.issue)
        }
    }

    private fun addWindowFeedback(column: LinearLayout, notice: PairFailureNotice, previous: PairFailureNotice?) {
        addInspectionSummary(column, notice.assessment)
        val summary = blockedWindowSummary(notice.assessment) { appDisplayLabel(context, it) }
        if (summary.isEmpty()) return
        UiKit.add(column, UiKit.text(context, palette, summary, 14f, bold = true).apply {
            background = UiKit.rounded(context, palette.inset, 10)
            setPadding(dp(9), dp(6), dp(9), dp(6))
        }, topDp = 5)
        addButton(column, "차단 창 정보") { openBlockedWindowDetails(notice, previous) }
    }

    private fun addInspectionSummary(column: LinearLayout, assessment: SafetyAssessment) {
        val summary = connectionInspectionSummary(assessment) ?: return
        UiKit.add(column, UiKit.text(context, palette, summary, 12f, secondary = true), topDp = 3)
    }

    private fun openBlockedWindowDetails(notice: PairFailureNotice, previous: PairFailureNotice?) {
        if (thumb == null || menu == null || calibrating) return
        val displayed = notice.assessment
        val details = displayed.blockedWindows ?: return
        // Replacing the error panel must not resume capture between the two views.
        closeMenu(notifyVisibility = false)
        val column = panel()
        UiKit.add(column, UiKit.text(context, palette, "차단 창 정보", 18f, bold = true).apply {
            isAccessibilityHeading = true
        }, bottomDp = 6)
        val guidance = extraAppWindowGuidance(displayed) ?: failureGuidance(displayed)
        UiKit.add(column, UiKit.text(context, palette, guidance, 13f).apply {
            background = UiKit.rounded(context, palette.tint(palette.warning), 12)
            setPadding(dp(9), dp(8), dp(9), dp(8))
        }, bottomDp = 4)
        addInspectionSummary(column, displayed)
        val source = "DualTouch ${BuildConfig.VERSION_NAME} · API ${Build.VERSION.SDK_INT} · ${notice.label}"
        UiKit.add(column, UiKit.text(context, palette, source, 13f, secondary = true), bottomDp = 4)
        val count = if (details.totalCount == details.windows.size) {
            "검사에 포함된 창 ${details.totalCount}개"
        } else {
            "검사에 포함된 창 ${details.totalCount}개 중 ${details.windows.size}개 표시"
        }
        UiKit.add(column, UiKit.text(context, palette, count, 14f, bold = true), topDp = 4, bottomDp = 6)
        details.windows.forEach { window ->
            val info = UiKit.card(context, palette, padding = 10)
            val application = if (window.controlReason != null) "Android 시스템"
                else window.ownerLabel { appDisplayLabel(context, it) }
            UiKit.add(info, UiKit.text(context, palette, application, 15f, bold = true))
            UiKit.add(info, UiKit.text(context, palette, blockedWindowType(window), 13f, secondary = true),
                topDp = 4)
            blockedWindowDiagnostic(window, displayed.issue)?.let { reason ->
                UiKit.add(info, UiKit.text(context, palette, reason, 14f, bold = true).apply {
                    setTextColor(palette.warning)
                }, topDp = 6)
            }
            window.samsungReason?.let { reason ->
                UiKit.add(info, UiKit.text(context, palette, reason.message(), 14f), topDp = 4)
            }
            val position = window.overlapLabel() ?: samsungPaneOrderLabel(window.samsungPaneLayers) ?: windowPositionLabel(
                window.area, candidate = displayed.issue == SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            )
            UiKit.add(info, UiKit.text(context, palette, position, 13f, secondary = true), topDp = 4)
            samsungTouchLabel(window)?.let { label ->
                UiKit.add(info, UiKit.text(context, palette, label, 13f), topDp = 4)
            }
            UiKit.add(column, info, bottomDp = 6)
        }
        addPairSearchActions(column, previous)
        if (!showMenuBesideThumb(column, 316)) {
            onMenuVisibilityChanged(false)
        }
    }

    private fun blockedWindowType(window: BlockedWindowDetail): String {
        val label = windowTypeLabel(window.platformType) ?: "분류되지 않은 창"
        return "$label · Android 창 유형 번호 ${window.platformType ?: "확인 불가"}"
    }

    private fun addPairSearchActions(column: LinearLayout, previous: PairFailureNotice?) {
        if (safeWindowBounds().width() >= dp(300) && context.resources.configuration.fontScale <= 1.3f) {
            val actions = UiKit.panePair(context, 8, 0.5f)
            addButton(actions.primary, "다시 검색") { openPairSelection(previous, refreshWindows = true) }
            addButton(actions.secondary, "닫기") { closeMenu() }
            UiKit.add(column, actions.row)
        } else {
            addButton(column, "다시 검색") { openPairSelection(previous, refreshWindows = true) }
            addButton(column, "닫기") { closeMenu() }
        }
    }

    private fun cancelRunRequest() {
        pendingRunRequest?.let { displayHandler.removeCallbacks(it) }
        pendingRunRequest = null
    }

    fun rejectPendingStart(failure: SafetyAssessment) {
        if (pendingRunRequest == null) return
        cancelRunRequest()
        showRunFailure(PairFailureNotice("직전 실행 실패", failure))
    }

    private fun showRunFailure(failure: PairFailureNotice) {
        when (failure.assessment.issue) {
            SafetyIssue.UNAPPROVED_PAIR, SafetyIssue.PAIR_CHANGED, SafetyIssue.MISSING_PAIR,
            SafetyIssue.INPUT_FINISHING -> openMenu(failure)
            else -> if (stateProvider().canRetry) openMenu(failure) else showRequestFailure(failure)
        }
    }

    private fun requestRunAfterMenuRemoval(requested: ThumbMenuState) {
        if (pendingRunRequest != null) return
        val selectedThumb = thumb ?: return
        if (menu == null || calibrating || runningProvider()) return
        onMenuVisibilityChanged(true)
        if (thumb !== selectedThumb) return
        closeMenu(notifyVisibility = false)
        val start = object : Runnable {
            override fun run() {
                if (pendingRunRequest !== this) return
                pendingRunRequest = null
                if (thumb !== selectedThumb || menu != null || calibrating || runningProvider()) return
                if (menuState() != requested) {
                    openMenu()
                    return
                }
                // This remains an explicit single request. The service must
                // freshly verify the approved pair, environment and input state.
                val issue = onRunRequest(true)
                if (thumb !== selectedThumb) return
                if (issue == SafetyIssue.NONE) {
                    onMenuVisibilityChanged(false)
                    updateThumbState()
                    return
                }
                showRunFailure(PairFailureNotice("직전 실행 실패", failureAssessmentProvider(issue)))
            }
        }
        pendingRunRequest = start
        updateThumbState()
        // A clean first frame can start immediately. If Android is still
        // removing the menu, keep the bounded fallback. Never run both.
        displayHandler.postDelayed(start, MENU_SETTLE_MS)
        selectedThumb.view.postOnAnimation {
            if (pendingRunRequest === start && thumb === selectedThumb && onCheckMenuRemoval() &&
                pendingRunRequest === start) {
                displayHandler.removeCallbacks(start)
                displayHandler.post(start)
            }
        }
    }

    private fun cancelPairConfirmation() {
        pendingPairConfirmation?.let { displayHandler.removeCallbacks(it) }
        pendingPairConfirmation = null
    }

    private fun confirmPair(side: TouchSide, approval: AppPairApproval) {
        if (pairSearch.pending) return
        cancelPairConfirmation()
        val selectedThumb = thumb ?: return
        if (menu == null || calibrating) return
        // Explicit selection stops any previous run. The displayed approval is
        // not installed until a fresh inspection after removing the menu.
        onMenuVisibilityChanged(true)
        if (thumb !== selectedThumb) return
        val stopped = onDirectionSelected()
        if (stopped != SafetyIssue.NONE) {
            showRequestFailure(PairFailureNotice("직전 연결 승인 실패", failureAssessmentProvider(stopped)))
            return
        }
        closeMenu(notifyVisibility = false)
        val ticket = pairSearch.begin(approving = true)
        updateThumbState()
        val confirm = object : Runnable {
            override fun run() {
                if (pendingPairConfirmation !== this) return
                pendingPairConfirmation = null
                if (thumb !== selectedThumb || menu != null || calibrating || !pairSearch.isCurrent(ticket)) return
                onConnectApps(side, approval, { pairSearch.isCurrent(ticket) }) { issue ->
                    if (pairSearch.accept(ticket) && thumb === selectedThumb && menu == null && !calibrating) {
                        if (issue == SafetyIssue.NONE) {
                            positionThumb(approval.leftBounds, approval.rightBounds, side)
                            // Keep capture paused. Only a fresh click in this new menu may request Start.
                            openMenu()
                        } else {
                            showRequestFailure(PairFailureNotice("직전 연결 승인 실패", failureAssessmentProvider(issue)))
                        }
                    }
                }
            }
        }
        pendingPairConfirmation = confirm
        // Let WindowManager publish the new topology; no capture is permitted
        // during this interval. Do not retry a rejected approval automatically.
        displayHandler.postDelayed(confirm, MENU_SETTLE_MS)
    }

    private fun beginCalibration() {
        val selectedThumb = thumb ?: return
        if (menu == null || calibrating) return
        cancelCalibrationExit()
        onMenuVisibilityChanged(true)
        if (thumb !== selectedThumb) return
        val stopped = onCalibrationStart()
        if (thumb !== selectedThumb) return
        if (stopped != SafetyIssue.NONE) {
            showRequestFailure(PairFailureNotice("영점 조절 실패", SafetyAssessment(null, stopped)))
            return
        }
        // Read the actual approved pair while its menu is still attached.
        val assessment = pairProvider()
        val pair = assessment.pair
        if (!assessment.allowed || pair == null) {
            showRequestFailure(PairFailureNotice("영점 조절 실패", assessment))
            return
        }
        val side = sideProvider()
        val session = CalibrationSession(pair, side, safeInsetPx())
        fun newDragPreview() = CalibrationDragPreview(
            isCurrent = { isCurrentCalibration(session) },
            verifyLayout = { verifyCalibration(session) },
        )
        val saved = calibrationSavedProvider(pair, side)
        var feedback: TextView? = null
        fun offsetText(): String = String.format(Locale.KOREA,
            "보정값: 가로 %+.1f%% · 세로 %+.1f%%", draftOffset.dx * 100f, draftOffset.dy * 100f)
        fun showFeedback(message: String? = null) {
            feedback?.text = if (message == null) offsetText() else offsetText() + "\n" + message
        }
        // Never notify an input-resume transition between two modal overlays.
        calibrationSession = session
        closeMenu(notifyVisibility = false)
        // Keep the real control's accessibility root available. The existing
        // "보정" state is shown and menu/drag input is disabled during editing.
        updateThumbState()

        val source = pair.source(side).bounds
        val target = pair.target(side).bounds
        draftOffset = calibrationProvider(pair, side)
        val defaultAxis = CalibrationGuide.defaultAxis(pair.orientation)
        guideAxis = runCatching {
            GuideAxis.valueOf(
                guidePrefs.getString("axis_${pair.orientation.name}", defaultAxis.name)
                    ?: defaultAxis.name
            )
        }.getOrDefault(defaultAxis)
        guidePercent = CalibrationGuide.clampPercent(guidePrefs.getInt(
            "position_${pair.orientation.name}_${guideAxis.name}",
            CalibrationGuide.DEFAULT_PERCENT,
        ))
        val startRed = CalibrationGuide.reference(source, guideAxis, guidePercent)
        if (startRed == null) {
            endCalibration()
            Toast.makeText(context, "현재 창에서 기준점을 만들 수 없습니다. 앱을 다시 연결해 주세요.", Toast.LENGTH_LONG).show()
            return
        }
        val startWhite = CoordinateMapper.map(source, target, startRed.x, startRed.y,
            session.insetPx, draftOffset)
        if (startWhite == null || !showGuides(pair)) {
            endCalibration()
            Toast.makeText(context, "기준점이 안전 영역을 벗어났습니다. 창 크기와 기준선 위치를 확인해 주세요.", Toast.LENGTH_LONG).show()
            return
        }

        val a = appearanceSettings.get()
        red = createMarker(startRed, "직접", a.directColor,
            AppearanceRules.readableTextColor(a.directColor), Color.WHITE)
        white = createMarker(startWhite, "자동", a.automaticColor,
            AppearanceRules.readableTextColor(a.automaticColor), Color.DKGRAY)
        if (red == null || white == null) {
            endCalibration()
            Toast.makeText(context, "영점 표시를 열 수 없습니다. 접근성 상태를 확인해 주세요.", Toast.LENGTH_LONG).show()
            return
        }

        red?.let { marker ->
            val preview = newDragPreview()
            configureDrag(marker.view, marker.layout, onMove = { x, y ->
                if (!preview.allowUpdate()) return@configureDrag
                val requestedRed = TapPoint(
                    x + marker.view.width / 2f,
                    y + marker.view.height / 2f)
                val proposed = ThumbReferenceMotion.moveSourceTogether(
                    source, target, requestedRed, draftOffset, session.insetPx,
                ) ?: run {
                    showFeedback("직접점과 자동점을 모두 안전 영역 안에 놓아 주세요.")
                    return@configureDrag
                }
                moveCenter(marker, proposed.first)
                white?.let { moveCenter(it, proposed.second) }
                showFeedback()
            }, onTap = {}, onDragStart = preview::startTracking, onDragEnd = preview::stopTracking)
        }
        fun moveAutomatic(request: (Marker) -> TapPoint) {
            val direct = red?.let(::center) ?: return
            val automatic = white ?: return
            val requested = request(automatic)
            val offset = ThumbReferenceMotion.moveAutomaticOnly(
                source, target, direct, requested, session.insetPx,
            ) ?: run {
                showFeedback("자동점이 안전 영역 또는 허용 보정 범위를 벗어났습니다.")
                return
            }
            draftOffset = offset
            moveCenter(automatic, requested)
            showFeedback()
        }

        white?.let { marker ->
            val preview = newDragPreview()
            configureDrag(marker.view, marker.layout, onMove = { x, y ->
                if (!preview.allowUpdate()) return@configureDrag
                moveAutomatic { TapPoint(x + it.view.width / 2f, y + it.view.height / 2f) }
            }, onTap = {}, onDragStart = preview::startTracking, onDragEnd = preview::stopTracking)
        }

        val bounds = safeWindowBounds()
        val frame = panel(maxMenuHeight(bounds))
        val column = UiKit.column(context)
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            addView(column)
        }
        // Only the settings body gives up height when the panel reaches the screen limit.
        frame.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
        ))
        val folded = if (pair.orientation == SplitOrientation.VERTICAL) {
            UiKit.column(context).apply { visibility = View.GONE }
                .also { UiKit.add(frame, it) }
        } else null
        var expandedPosition: Pair<Int, Int>? = null

        fun setFolded(value: Boolean) {
            val controls = folded ?: return
            if (!calibrating || menu !== frame) return
            val layout = frame.layoutParams as? WindowManager.LayoutParams ?: return
            // Keep the same attached modal and actual reference markers. A
            // position change affects only this panel, not input or calibration.
            if (value) {
                val safe = safeWindowBounds()
                val markerBounds = listOfNotNull(red?.view, white?.view).map { view ->
                    val at = IntArray(2)
                    view.getLocationOnScreen(at)
                    ScreenRect(at[0], at[1], at[0] + view.width, at[1] + view.height)
                }
                if (markerBounds.size != 2 || markerBounds.any { !it.isValid }) return
                val obstacles = markerBounds + listOfNotNull(thumb?.view).map { view ->
                    val at = IntArray(2)
                    view.getLocationOnScreen(at)
                    ScreenRect(at[0], at[1], at[0] + view.width, at[1] + view.height)
                }.filter { it.isValid }
                scroll.visibility = View.GONE
                controls.visibility = View.VISIBLE
                val width = layout.width.coerceAtMost(safe.width()).coerceAtLeast(1)
                frame.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                val place = com.hebi.dualtouch.core.CalibrationPanelPlacement.find(
                    ScreenRect(safe.left, safe.top, safe.right, safe.bottom),
                    width, frame.measuredHeight, obstacles, layout.x, layout.y, dp(4))
                if (place == null) {
                    controls.visibility = View.GONE
                    scroll.visibility = View.VISIBLE
                    frame.requestLayout()
                    Toast.makeText(context, "기준점을 가리지 않는 패널 공간이 부족합니다.", Toast.LENGTH_SHORT).show()
                    return
                }
                expandedPosition = layout.x to layout.y
                layout.x = place.left
                layout.y = place.top
            } else {
                val original = expandedPosition ?: return
                scroll.visibility = View.VISIBLE
                controls.visibility = View.GONE
                layout.x = original.first
                layout.y = original.second
                expandedPosition = null
            }
            try {
                windowManager.updateViewLayout(frame, layout)
            } catch (_: RuntimeException) {
                // Do not continue editing with an uncertain overlay state.
                endCalibration()
                return
            }
            frame.requestLayout()
            if (!value) scroll.post { if (calibrating && menu === frame) scroll.scrollTo(0, 0) }
        }
        folded?.let { controls ->
            addButton(controls, "영점 설정 펼치기") { setFolded(false) }
        }
        UiKit.add(column, UiKit.text(context, palette, "영점 조절", 18f, true).apply {
            setPadding(dp(4), dp(4), dp(4), dp(8))
        })
        if (folded != null) {
            addButton(column, "기준점 조절 · 패널 접기") { setFolded(true) }
        }
        val layoutLabel = if (pair.orientation == SplitOrientation.HORIZONTAL) {
            "가로 (좌·우)"
        } else {
            "세로 (상·하)"
        }
        column.addView(TextView(context).apply {
            text = context.getString(R.string.calibration_layout, layoutLabel)
            textSize = 13f
            setTextColor(palette.text)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        })
        column.addView(TextView(context).apply {
            setText(R.string.calibration_help)
            textSize = 13f
            setTextColor(palette.text)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        })
        UiKit.add(column, UiKit.text(context, palette,
            if (saved) "저장된 영점 있음" else "미보정 · 기본값", 13f, secondary = true))
        val guideNotice = TextView(context).apply {
            setText(R.string.calibration_guide)
            textSize = 12f
            setTextColor(palette.secondary)
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        column.addView(guideNotice)
        val axisButton = UiKit.action(context, palette, "", primary = false)
        fun axisLabel() = if (guideAxis == GuideAxis.VERTICAL) "세로 기준선" else "가로 기준선"
        axisButton.text = context.getString(R.string.calibration_axis, axisLabel())
        column.addView(axisButton)
        val positionLabel = TextView(context).apply {
            textSize = 14f
            setTextColor(palette.text)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        positionLabel.text = context.getString(R.string.calibration_position, guidePercent)
        column.addView(positionLabel)
        val positionSlider = SeekBar(context).apply {
            max = CalibrationGuide.MAX_PERCENT - CalibrationGuide.MIN_PERCENT
            progress = guidePercent - CalibrationGuide.MIN_PERCENT
            minHeight = dp(52)
            progressTintList = android.content.res.ColorStateList.valueOf(palette.text)
            thumbTintList = android.content.res.ColorStateList.valueOf(palette.text)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(palette.line)
            contentDescription = "중앙 기준선 위치 조절"
        }
        axisButton.setOnClickListener {
            val next = if (guideAxis == GuideAxis.VERTICAL) GuideAxis.HORIZONTAL
                else GuideAxis.VERTICAL
            val nextPercent = CalibrationGuide.clampPercent(guidePrefs.getInt(
                "position_${pair.orientation.name}_${next.name}",
                CalibrationGuide.DEFAULT_PERCENT,
            ))
            if (verifyCalibration(session) && previewGuide(session, next, nextPercent)) {
                positionSlider.progress = guidePercent - CalibrationGuide.MIN_PERCENT
                positionLabel.text = context.getString(R.string.calibration_position, guidePercent)
                axisButton.text = context.getString(R.string.calibration_axis, axisLabel())
                guideNotice.setText(R.string.calibration_axis_changed)
                showFeedback()
            } else {
                guideNotice.setText(R.string.calibration_invalid)
            }
        }
        val guidePreview = newDragPreview()
        positionSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar?) = guidePreview.startTracking()
            override fun onStopTrackingTouch(seekBar: SeekBar?) = guidePreview.stopTracking()
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || !guidePreview.allowUpdate()) return
                val requested = CalibrationGuide.MIN_PERCENT + progress
                if (previewGuide(session, guideAxis, requested)) {
                    positionLabel.text = context.getString(R.string.calibration_position, guidePercent)
                    guideNotice.setText(R.string.calibration_changed)
                } else {
                    positionSlider.progress = guidePercent - CalibrationGuide.MIN_PERCENT
                    guideNotice.setText(R.string.calibration_outside)
                }
            }
        })
        column.addView(positionSlider)
        val range = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        range.addView(UiKit.text(context, palette, "20%", 12f, secondary = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        range.addView(UiKit.text(context, palette, "80%", 12f, secondary = true))
        UiKit.add(column, range, bottomDp = 4)
        addButton(column, "중앙 기준선 50%") {
            if (verifyCalibration(session) && previewGuide(session, guideAxis, CalibrationGuide.DEFAULT_PERCENT)) {
                positionSlider.progress = guidePercent - CalibrationGuide.MIN_PERCENT
                positionLabel.text = context.getString(R.string.calibration_position, guidePercent)
                guideNotice.setText(R.string.calibration_centered)
            }
        }
        UiKit.add(column, UiKit.text(context, palette, "자동점 미세 이동", 14f, true), topDp = 12)
        val calibrationStatus = UiKit.text(context, palette, offsetText(), 13f).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        feedback = calibrationStatus
        UiKit.add(column, calibrationStatus, topDp = 4)
        val nudge = dp(2).toFloat()
        fun addNudge(parent: LinearLayout, direction: String, dx: Float, dy: Float) {
            addButton(parent, direction) {
                if (!verifyCalibration(session)) return@addButton
                moveAutomatic { marker ->
                    val position = center(marker)
                    TapPoint(position.x + dx, position.y + dy)
                }
            }.contentDescription = "자동점 미세 이동, $direction"
        }
        val horizontal = UiKit.panePair(context, 8, 0.5f)
        addNudge(horizontal.primary, "왼쪽", -nudge, 0f)
        addNudge(horizontal.secondary, "오른쪽", nudge, 0f)
        UiKit.add(column, horizontal.row)
        val vertical = UiKit.panePair(context, 8, 0.5f)
        addNudge(vertical.primary, "위", 0f, -nudge)
        addNudge(vertical.secondary, "아래", 0f, nudge)
        UiKit.add(column, vertical.row)
        val actions = UiKit.panePair(context, 8, 0.60f)
        val saveButton = addButton(actions.primary, "영점 저장", primary = true) {
            if (!verifyCalibration(session)) return@addButton
            val redPoint = red?.let(::center)
            val whitePoint = white?.let(::center)
            val corrected = if (redPoint != null && whitePoint != null) {
                ThumbReferenceMotion.moveAutomaticOnly(
                    source, target, redPoint, whitePoint, safeInsetPx())
            } else null
            if (corrected == null) {
                val message = "터치점을 앱의 안전 입력 영역 안에 놓아 주세요."
                guideNotice.text = message
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            } else {
                if (!onCalibrationSaved(pair, side, corrected)) {
                    endCalibration()
                    return@addButton
                }
                guidePrefs.edit()
                    .putString("axis_${pair.orientation.name}", guideAxis.name)
                    .putInt("position_${pair.orientation.name}_${guideAxis.name}", guidePercent)
                    .apply()
                endCalibration()
                Toast.makeText(context, "현재 연결과 방향의 영점을 저장했습니다.", Toast.LENGTH_SHORT).show()
            }
        }
        val cancelButton = addButton(actions.secondary, "취소") { endCalibration() }
        for (button in listOf(saveButton, cancelButton)) {
            button.setSingleLine(false)
            button.ellipsize = null
            button.setPadding(dp(8), button.paddingTop, dp(8), button.paddingBottom)
        }
        UiKit.add(frame, actions.row, topDp = 4)
        addButton(column, "영점 초기화") {
            if (!isCurrentCalibration(session)) return@addButton
            val reset = onCalibrationReset(pair, side)
            if (reset) {
                guidePrefs.edit()
                    .remove("axis_${pair.orientation.name}")
                    .remove("position_${pair.orientation.name}_VERTICAL")
                    .remove("position_${pair.orientation.name}_HORIZONTAL")
                    .apply()
            }
            endCalibration()
            Toast.makeText(context, if (reset) "현재 방향의 영점을 초기화했습니다." else "창이 변경되어 초기화할 수 없습니다. 다시 연결해 주세요.", Toast.LENGTH_LONG).show()
        }

        val panelWidth = dp(276).coerceAtMost(bounds.width())
        val preferredX = if (pair.orientation == SplitOrientation.HORIZONTAL && bounds.width() >= dp(720)) {
            (pair.left.bounds.right + pair.right.bounds.left) / 2 - panelWidth / 2
        } else bounds.left + dp(10)
        if (!attachMenu(frame, bounds, panelWidth, preferredX, bounds.top + dp(12))) {
            endCalibration()
        }
    }

    private fun isCurrentCalibration(session: CalibrationSession): Boolean {
        if (calibrationSession !== session) return false
        if (connectedPairProvider() != null && session.side == sideProvider()) return true
        endCalibration()
        return false
    }

    private fun verifyCalibration(session: CalibrationSession): Boolean {
        if (!isCurrentCalibration(session)) return false
        val assessment = pairProvider()
        if (assessment.allowed && assessment.pair == session.pair) return true
        endCalibration()
        return false
    }

    private fun previewGuide(
        session: CalibrationSession,
        nextAxis: GuideAxis,
        nextPercent: Int,
    ): Boolean {
        val pair = session.pair
        val source = pair.source(session.side).bounds
        val target = pair.target(session.side).bounds
        val requestedRed = CalibrationGuide.reference(source, nextAxis, nextPercent)
            ?: return false
        val proposed = ThumbReferenceMotion.moveSourceTogether(
            source, target, requestedRed, draftOffset, session.insetPx,
        ) ?: return false
        val thickness = dp(2)
        val leftLine = CalibrationGuide.line(pair.left.bounds, nextAxis, nextPercent, thickness) ?: return false
        val rightLine = CalibrationGuide.line(pair.right.bounds, nextAxis, nextPercent, thickness) ?: return false
        try {
            // Keep the existing guide window identities during slider updates.
            moveGuide(guideSegments[0], leftLine)
            moveGuide(guideSegments[1], rightLine)
        } catch (_: RuntimeException) {
            endCalibration()
            return false
        }
        guideAxis = nextAxis
        guidePercent = CalibrationGuide.clampPercent(nextPercent)
        red?.let { moveCenter(it, proposed.first) }
        white?.let { moveCenter(it, proposed.second) }
        return true
    }

    private fun moveGuide(segment: GuideSegment, line: ScreenRect) {
        val layout = segment.layout
        if (layout.x == line.left && layout.y == line.top &&
            layout.width == line.width && layout.height == line.height) return
        layout.x = line.left
        layout.y = line.top
        layout.width = line.width
        layout.height = line.height
        windowManager.updateViewLayout(segment.view, layout)
    }

    private fun clearGuides() {
        guideSegments.forEach { safeRemove(it.view) }
        guideSegments.clear()
    }

    private fun showGuides(pair: WindowPair): Boolean {
        clearGuides()
        val a = drawGuide(pair.left.bounds) ?: return false
        guideSegments.add(a)
        val b = drawGuide(pair.right.bounds) ?: run {
            clearGuides()
            return false
        }
        guideSegments.add(b)
        return true
    }

    private fun drawGuide(bounds: ScreenRect): GuideSegment? {
        val line = CalibrationGuide.line(bounds, guideAxis, guidePercent, dp(2))
            ?: return null
        val guide = View(context).apply {
            setBackgroundColor(Color.rgb(105, 105, 105))
            alpha = 0.75f
            // Real accessible guide identity, not an ownership exemption.
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = "영점 기준선 · 표시용"
            isClickable = false
            isFocusable = false
        }
        val layout = params(line.width, line.height, line.left, line.top).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return try {
            windowManager.addView(guide, layout)
            GuideSegment(guide, layout)
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun createMarker(
        point: TapPoint,
        label: String,
        background: Int,
        foreground: Int,
        border: Int,
    ): Marker? {
        val a = appearanceSettings.get()
        val size = dp(a.markerSizeDp)
        val view = circle(label, background, foreground, size, border)
        view.alpha = a.markerOpacityPercent / 100f
        view.textSize = 12f
        view.contentDescription = if (label == "자동") {
            "자동 터치 보정점. 드래그하면 이 점만 움직입니다"
        } else {
            "직접 터치 보정점. 드래그하면 두 점이 함께 움직입니다"
        }
        val layout = params(size, size,
            (point.x - size / 2).toInt(),
            (point.y - size / 2).toInt())
        return try {
            windowManager.addView(view, layout)
            Marker(view, layout)
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun cancelCalibrationExit() {
        pendingCalibrationExit?.let { displayHandler.removeCallbacks(it) }
        pendingCalibrationExit = null
    }

    private fun endCalibration() {
        cancelCalibrationExit()
        calibrationSession = null
        clearCalibration()
        closeMenu(notifyVisibility = false)
        val selectedThumb = thumb ?: return
        selectedThumb.view.visibility = View.VISIBLE
        // Finish while the modal pause is still in place. A transient missing
        // window can request one more layout read before this pause is lifted.
        val finish = object : Runnable {
            private var allowRetry = true

            override fun run() {
                if (pendingCalibrationExit !== this || thumb !== selectedThumb || calibrating ||
                    menu != null || pendingPairConfirmation != null || pendingRunRequest != null) return
                val retry = onCalibrationDismissed(allowRetry)
                if (pendingCalibrationExit !== this) return
                if (retry) {
                    allowRetry = false
                    displayHandler.postDelayed(this, 300L)
                } else {
                    pendingCalibrationExit = null
                    updateThumbState()
                }
            }
        }
        pendingCalibrationExit = finish
        updateThumbState()
        displayHandler.postDelayed(finish, 300L)
    }

    private fun clearCalibration() {
        clearGuides()
        red?.let { safeRemove(it.view) }
        white?.let { safeRemove(it.view) }
        red = null
        white = null
    }

    private fun moveCenter(marker: Marker, center: TapPoint) {
        val x = (center.x - marker.view.width / 2f).toInt()
        val y = (center.y - marker.view.height / 2f).toInt()
        if (marker.layout.x != x || marker.layout.y != y) move(marker, x, y)
    }

    private fun move(marker: Marker, x: Int, y: Int) {
        marker.layout.x = x
        marker.layout.y = y
        try {
            windowManager.updateViewLayout(marker.view, marker.layout)
        } catch (_: RuntimeException) {
            // Android may remove the overlay when the accessibility service stops.
        }
    }

    private fun center(marker: Marker): TapPoint {
        val position = IntArray(2)
        marker.view.getLocationOnScreen(position)
        return TapPoint(position[0] + marker.view.width / 2f,
            position[1] + marker.view.height / 2f)
    }

    private fun closeMenu(notifyVisibility: Boolean = true) {
        cancelPairSearch()
        val target = menu ?: return
        clearMainMenu()
        menu = null
        safeRemove(target)
        if (notifyVisibility) onMenuVisibilityChanged(false)
    }

    private fun safeRemove(view: View) {
        try {
            windowManager.removeViewImmediate(view)
        } catch (_: RuntimeException) { }
    }

    private fun configureDrag(
        view: View,
        layout: WindowManager.LayoutParams,
        onMove: (Int, Int) -> Unit,
        onTap: () -> Unit,
        onDragStart: () -> Unit = {},
        onDragEnd: () -> Unit = {},
    ) {
        var downX = 0f
        var downY = 0f
        var initialX = 0
        var initialY = 0
        var moved = false

        view.setOnClickListener { onTap() }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    initialX = layout.x
                    initialY = layout.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val pastSlop = abs(event.rawX - downX) > dp(7) ||
                        abs(event.rawY - downY) > dp(7)
                    if (!moved && pastSlop) {
                        moved = true
                        onDragStart()
                    }
                    if (moved) {
                        onMove(
                            initialX + (event.rawX - downX).toInt(),
                            initialY + (event.rawY - downY).toInt())
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) onDragEnd() else view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (moved) onDragEnd()
                    true
                }
                else -> false
            }
        }
    }

    private fun circle(
        label: String,
        backgroundColor: Int,
        textColor: Int,
        size: Int,
        borderColor: Int,
    ) = TextView(context).apply {
        text = label
        textSize = if (label == "◎") 28f else 12f
        gravity = Gravity.CENTER
        setTextColor(textColor)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(backgroundColor)
            setStroke(dp(2), borderColor)
        }
        minHeight = size
        minWidth = size
    }

    private fun panel(maxHeight: Int? = null) = object : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val boundedHeightSpec = if (maxHeight != null &&
                (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED ||
                    View.MeasureSpec.getSize(heightMeasureSpec) > maxHeight)
            ) View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST) else heightMeasureSpec
            super.onMeasure(widthMeasureSpec, boundedHeightSpec)
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = UiKit.rounded(context, palette.surface, 16, palette.line)
    }

    private fun addButton(parent: LinearLayout, label: String, primary: Boolean = false, action: () -> Unit): Button {
        val button = UiKit.action(context, palette, label, primary = primary).apply {
            setSingleLine(false)
            ellipsize = null
            setOnClickListener { if (isAttachedToWindow && isEnabled) action() }
        }
        UiKit.add(parent, button, topDp = 4)
        return button
    }

    private fun safeWindowBounds(): Rect {
        val metrics = windowManager.currentWindowMetrics
        val bounds = metrics.bounds
        val insets = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val left = bounds.left + insets.left
        val top = bounds.top + insets.top
        return Rect(
            left, top,
            (bounds.right - insets.right).coerceAtLeast(left + 1),
            (bounds.bottom - insets.bottom).coerceAtLeast(top + 1)
        )
    }

    private fun maxMenuHeight(safe: Rect): Int = (safe.height() - dp(8)).coerceAtLeast(1)

    private fun showMenuBesideThumb(content: LinearLayout, widthDp: Int, keepThumbVisible: Boolean = false): Boolean {
        val marker = thumb ?: return false
        val control = marker.view
        // Approval can move the thumb and open the next menu in one frame.
        // The view's measured screen location still describes the old pane until layout.
        val position = if (keepThumbVisible) intArrayOf(marker.layout.x, marker.layout.y)
            else IntArray(2).also(control::getLocationOnScreen)
        val safe = safeWindowBounds()
        val leftSpace = position[0] - safe.left - dp(8)
        val right = position[0] + control.width + dp(8)
        val rightSpace = safe.right - right
        val sideSpace = maxOf(leftSpace, rightSpace)
        var width = dp(widthDp).coerceAtMost(safe.width())
        if (keepThumbVisible && sideSpace < width) {
            if (sideSpace >= dp(216)) {
                width = sideSpace
            } else {
                // The thumb closes the menu. Keep it reachable even in the middle of a narrow screen.
                val above = position[1] - dp(8)
                val below = position[1] + control.height + dp(8)
                if (above - safe.top > safe.bottom - below) {
                    safe.bottom = above.coerceIn(safe.top + 1, safe.bottom)
                } else {
                    safe.top = below.coerceIn(safe.top, safe.bottom - 1)
                }
            }
        }
        val x = if (rightSpace >= width || rightSpace >= leftSpace) right else position[0] - dp(8) - width
        val availableHeight = maxMenuHeight(safe)
        val scrollView = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxHeight = View.MeasureSpec.makeMeasureSpec(
                    availableHeight, View.MeasureSpec.AT_MOST
                )
                super.onMeasure(widthMeasureSpec, maxHeight)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            isFillViewport = false
            addView(content)
        }
        return attachMenu(scrollView, safe, width, x, position[1])
    }

    private fun attachMenu(content: View, safe: Rect, width: Int, requestedX: Int, requestedY: Int): Boolean {
        content.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxMenuHeight(safe), View.MeasureSpec.AT_MOST)
        )
        val height = content.measuredHeight.coerceAtLeast(1)
        val x = requestedX.coerceIn(
            safe.left, (safe.right - width).coerceAtLeast(safe.left)
        )
        val y = requestedY.coerceIn(
            safe.top, (safe.bottom - height).coerceAtLeast(safe.top)
        )
        return try {
            windowManager.addView(
                content,
                params(width, WindowManager.LayoutParams.WRAP_CONTENT, x, y)
            )
            menu = content
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun params(width: Int, height: Int, x: Int, y: Int) =
        WindowManager.LayoutParams(
            width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }

    private fun safeInsetPx(): Float {
        val size = appearanceSettings.get().markerSizeDp
        return max(dp(26), dp(size) / 2 + dp(4)).toFloat()
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}

