package com.hebi.dualtouch

import com.hebi.dualtouch.core.BlockedWindowArea
import com.hebi.dualtouch.core.BlockedWindowDetail
import com.hebi.dualtouch.core.BlockedWindowLayerRelation
import com.hebi.dualtouch.core.CaptionDiagnostic
import com.hebi.dualtouch.core.CaptionMismatch
import com.hebi.dualtouch.core.PaneOverlap

internal fun BlockedWindowArea.appLabel() = when (this) {
    BlockedWindowArea.LEFT -> "왼쪽 앱"
    BlockedWindowArea.RIGHT -> "오른쪽 앱"
    BlockedWindowArea.TOP -> "위쪽 앱"
    BlockedWindowArea.BOTTOM -> "아래쪽 앱"
    else -> null
}

internal fun CaptionDiagnostic.reasonText(): String = when (mismatch) {
    CaptionMismatch.NOT_AT_TOP -> "조절 영역(${widthPx}×${heightPx}px)이 검사 범위 상단에서 떨어져 있습니다."
    CaptionMismatch.PARTIAL_WIDTH -> "조절 영역이 검사 범위 상단의 일부만 덮습니다."
    CaptionMismatch.TOO_TALL -> "조절 영역 높이 ${heightPx}px가 한도 ${pairedLimitPx}px를 넘습니다."
    CaptionMismatch.SIDE_BOUNDS -> "조절창이 앱의 좌우 경계를 벗어납니다."
    CaptionMismatch.ABOVE_DISPLAY -> "조절창의 윗부분이 화면 밖에 있습니다."
    CaptionMismatch.EXTENDS_BELOW -> "조절창이 검사한 막대 아래까지 이어집니다."
    CaptionMismatch.NOT_SOLID -> "조절창의 터치 영역에 빈틈이 있습니다."
    CaptionMismatch.MISSING_PEER -> "같은 화면에서 반대편 앱 영역을 확인하지 못했습니다."
    CaptionMismatch.NOT_SIDE_BY_SIDE -> "두 창이 작업 영역을 채우는 좌우 분할 조건에 맞지 않습니다."
    CaptionMismatch.PANE_TOP -> "두 앱의 상단 위치가 다릅니다."
    CaptionMismatch.PEER_HEIGHT -> "막대 높이가 반대편 앱 높이의 1/8을 넘습니다."
    CaptionMismatch.NO_SPACE -> "막대 아래에 안전하게 누를 영역이 없습니다."
    CaptionMismatch.NO_PEER_SPACE -> "반대편 막대 아래에 안전하게 누를 영역이 없습니다."
    CaptionMismatch.CONTROL_COUNT -> "두 앱에 겹친 조절창을 한 쌍으로 확인할 수 없습니다."
    CaptionMismatch.PEER_FOCUSED -> "반대편 조절창이 입력을 받고 있습니다."
    CaptionMismatch.PEER_PIP -> "반대편 조절창은 작은 동영상 창의 메뉴입니다."
    CaptionMismatch.PEER_LAYER -> "반대편 조절창이 해당 앱보다 앞에 있지 않습니다."
    CaptionMismatch.PEER_ID -> "반대편 조절창을 다른 창과 구분하지 못했습니다."
    CaptionMismatch.PEER_WIDTH -> "반대편 조절창의 좌우 경계가 앱과 다릅니다."
    CaptionMismatch.PEER_TOP -> "두 조절창의 위쪽 경계가 다릅니다."
    CaptionMismatch.PEER_BOTTOM -> "두 조절창의 아래쪽 경계가 다릅니다."
    CaptionMismatch.PEER_REGION -> "반대편 조절창의 터치 영역을 확인하지 못했습니다."
    CaptionMismatch.PEER_NOT_SOLID -> "반대편 조절창의 터치 영역에 빈틈이 있습니다."
}

private fun PaneOverlap.position(): String = when {
    atLeft && atRight && atTop && atBottom -> "앱 전체 범위"
    atLeft && atRight -> when {
        atTop -> "상단 전체 폭"
        atBottom -> "하단 전체 폭"
        else -> "가로 전체 폭"
    }
    else -> listOfNotNull(
        "상단".takeIf { atTop }, "하단".takeIf { atBottom },
        "왼쪽".takeIf { atLeft }, "오른쪽".takeIf { atRight },
    ).joinToString("·").ifEmpty { "앱 안쪽" }
}

internal fun BlockedWindowDetail.overlapLabel(): String? {
    if (overlaps.isEmpty()) return null
    val lines = overlaps.map { overlap ->
        val app = overlap.area.appLabel() ?: "분할 앱"
        val order = when (overlap.relation) {
            BlockedWindowLayerRelation.AHEAD -> "${app}보다 앞"
            BlockedWindowLayerRelation.EQUAL -> "${app}과 같은 순서"
            BlockedWindowLayerRelation.BEHIND -> "${app}보다 뒤"
        }
        val touch = when (overlap.touchOverlap) {
            true -> "터치 영역 겹침"
            false -> "터치 영역 분리"
            null -> "터치 영역 미확인"
        }
        val shape = if (overlap.solid) "직사각형" else "빈틈 있음"
        "$order · $touch\n창 기준 ${overlap.position()} · ${overlap.widthPx}×${overlap.heightPx}px\n" +
            "겹친 영역 ${overlap.parts}조각 · $shape"
    }
    val check = caption?.let {
        "${it.area.appLabel()} 검사 범위 ${it.widthPx}×${it.heightPx}px\n" +
            "높이 한도 · 일반 ${it.ordinaryLimitPx}px · 한 쌍 ${it.pairedLimitPx}px"
    }
    return (lines + listOfNotNull(check)).joinToString("\n")
}
