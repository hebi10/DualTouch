package com.hebi.dualtouch.core

internal enum class ThumbMenuAction {
    CONNECT, START, STOP, SETTINGS, WAIT, SEARCHING,
}

/** Only a live service approval can offer Start. A search result is only an orientation hint. */
internal data class ThumbMenuState(
    val pair: WindowPair?,
    val side: TouchSide,
    val orientation: SplitOrientation?,
    val running: Boolean,
    val recovery: InputRecovery?,
    val searching: Boolean,
    val durationSeconds: Int = 0,
) {
    val action = when {
        searching -> ThumbMenuAction.SEARCHING
        recovery == InputRecovery.ACCESSIBILITY_SETTINGS -> ThumbMenuAction.SETTINGS
        recovery == InputRecovery.WAIT_FOR_ANDROID -> ThumbMenuAction.WAIT
        running -> ThumbMenuAction.STOP
        pair == null || recovery == InputRecovery.RECONNECT_PAIR -> ThumbMenuAction.CONNECT
        else -> ThumbMenuAction.START
    }
    val enabled = action != ThumbMenuAction.WAIT && action != ThumbMenuAction.SEARCHING
    val direction = when (action) {
        ThumbMenuAction.START, ThumbMenuAction.STOP -> pair?.orientation?.directionLabel(side)
        else -> null
    }
    val label = when (action) {
        ThumbMenuAction.CONNECT -> if (orientation == SplitOrientation.VERTICAL) {
            "상하 선택과 앱 연결"
        } else "좌우 선택과 앱 연결"
        ThumbMenuAction.START -> "연결 후 실행"
        ThumbMenuAction.STOP -> "중지"
        ThumbMenuAction.SETTINGS -> "시스템 접근성 설정"
        ThumbMenuAction.WAIT -> "이전 터치 종료 대기"
        ThumbMenuAction.SEARCHING -> "두 앱 확인 중"
    }
}

/** Each render owns its clicks, even when a later menu shows the same pair and action. */
internal class ThumbMenuActions {
    private var visible: ThumbMenuState? = null

    fun show(next: ThumbMenuState): Boolean {
        if (visible == next) return false
        visible = next
        return true
    }

    fun consume(shown: ThumbMenuState, current: ThumbMenuState): Boolean {
        if (visible !== shown || shown != current || !shown.enabled) return false
        clear()
        return true
    }

    fun clear() {
        visible = null
    }
}

internal fun ThumbUiState.withDragMode(running: Boolean, delayed: Boolean): ThumbUiState =
    if (running && delayed) copy(
        label = "$label\n지연",
        description = "${description.trimEnd('.')}. 지연 방식은 손을 뗀 뒤 드래그를 전달합니다.",
    ) else this
