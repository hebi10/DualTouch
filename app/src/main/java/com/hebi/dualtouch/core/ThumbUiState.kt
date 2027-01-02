package com.hebi.dualtouch.core

private const val START_GUIDANCE = "플로팅 버튼에서 ‘연결 후 실행’을 누르세요."

internal fun SplitOrientation.directionLabel(side: TouchSide): String {
    val first = side == TouchSide.LEFT
    return when (this) {
        SplitOrientation.HORIZONTAL -> if (first) "왼쪽 조작 → 오른쪽 전달" else "오른쪽 조작 → 왼쪽 전달"
        SplitOrientation.VERTICAL -> if (first) "위쪽 조작 → 아래쪽 전달" else "아래쪽 조작 → 위쪽 전달"
    }
}

internal enum class InputRecovery {
    WAIT_FOR_ANDROID,
    RETRY_SAME_PAIR,
    RECONNECT_PAIR,
    ACCESSIBILITY_SETTINGS,
}

// The same spoken label can mean ready, expired, or waiting for Android.
internal enum class ThumbStatus(val label: String) {
    CONNECT("연결"), READY("대기"), RUNNING("실행 중"), PAUSED("일시 정지"), PROCESSING("처리 중"),
    SEARCHING("검색"), APPROVING("확인"), PREPARING("준비 중"), CALIBRATING("보정"),
    WAITING("대기"), RETRY("대기"), EXPIRED("대기"), ERROR("오류"),
    DRAG_FURTHER("더 길게"), MOVE_INWARD("안쪽 터치"),
}

internal data class ThumbUiState(
    val status: ThumbStatus,
    val description: String,
    val recovery: InputRecovery? = null,
    val label: String = status.label,
    val remainingFraction: Float? = null,
    val blockedSide: TapBlock? = null,
) {
    val canRetry: Boolean get() = recovery == InputRecovery.RETRY_SAME_PAIR

    companion object {
        fun remainingSeconds(deadline: Long, now: Long): Int {
            if (deadline <= 0L || deadline <= now) return 0
            return ((deadline - now - 1L) / 1000L + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        fun resolve(connected: Boolean, running: Boolean, processing: Boolean,
                    paused: Boolean, calibrating: Boolean, issue: SafetyIssue?,
                    deadline: Long, now: Long, runExpired: Boolean = false,
                    durationSeconds: Int = 0): ThumbUiState {
            val unlimited = deadline == -1L
            val seconds = remainingSeconds(deadline, now)
            val remaining = if (seconds > 0 && durationSeconds > 0) {
                (seconds.toFloat() / durationSeconds).coerceAtMost(1f)
            } else null
            val expired = runExpired || (running && deadline > 0L && seconds == 0)
            val time = if (unlimited) "시간 제한 없음" else "남은 시간 ${seconds}초"
            return when {
                issue == SafetyIssue.INPUT_RECOVERY_REQUIRED || issue == SafetyIssue.CAPTURE_UNAVAILABLE ||
                    issue == SafetyIssue.TOUCH_EXPLORATION_ENABLED ->
                    ThumbUiState(ThumbStatus.ERROR, WindowSafetyPolicy.message(issue), InputRecovery.ACCESSIBILITY_SETTINGS)
                issue == SafetyIssue.INPUT_FINISHING || processing && (!running || expired) ->
                    ThumbUiState(ThumbStatus.WAITING, "이전 Android 터치 처리 종료 대기", InputRecovery.WAIT_FOR_ANDROID)
                calibrating -> ThumbUiState(ThumbStatus.CALIBRATING, "영점 조절 중 · 자동 입력 중지")
                !running && connected && issue?.canRetrySamePair() == true ->
                    ThumbUiState(ThumbStatus.RETRY, retryDescription(issue), InputRecovery.RETRY_SAME_PAIR)
                !connected && issue == SafetyIssue.TEMPORARY_INTERRUPTION ->
                    ThumbUiState(ThumbStatus.ERROR, "화면을 확인한 뒤 두 앱을 다시 연결해 주세요.", InputRecovery.RECONNECT_PAIR)
                !running && issue != null && issue != SafetyIssue.NONE ->
                    ThumbUiState(ThumbStatus.ERROR, WindowSafetyPolicy.message(issue), InputRecovery.RECONNECT_PAIR)
                !connected -> ThumbUiState(ThumbStatus.CONNECT, "분할 앱 연결 필요")
                expired ->
                    ThumbUiState(ThumbStatus.EXPIRED, "실행 시간이 끝났습니다. 계속하려면 $START_GUIDANCE", InputRecovery.RETRY_SAME_PAIR)
                !running || (!unlimited && seconds == 0) -> ThumbUiState(ThumbStatus.READY, "연결됨 · 실행 대기")
                processing -> ThumbUiState(ThumbStatus.PROCESSING, "터치 처리 중 · $time · 처리가 끝나면 다음 동작을 해 주세요",
                    remainingFraction = remaining)
                paused -> ThumbUiState(ThumbStatus.PAUSED, "입력 일시 중지 · $time", remainingFraction = remaining)
                else -> ThumbUiState(ThumbStatus.RUNNING, "실행 중 · $time · 볼륨 아래 긴급 중지",
                    label = if (unlimited) ThumbStatus.RUNNING.label else "${seconds}초",
                    remainingFraction = remaining)
            }
        }

        private fun retryDescription(issue: SafetyIssue): String {
            val guidance = when (issue) {
                SafetyIssue.KEYBOARD -> "키보드를 닫고 $START_GUIDANCE"
                SafetyIssue.TEMPORARY_INTERRUPTION -> WindowSafetyPolicy.message(issue)
                SafetyIssue.BLOCKING_WINDOW_CONTROL ->
                    "조절 메뉴가 열려 있으면 닫고 $START_GUIDANCE"
                SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE ->
                    "분할 앱의 입력 영역을 확인하지 못했습니다. 화면이 안정되면 $START_GUIDANCE"
                SafetyIssue.INPUT_INSPECTION_INCOMPLETE ->
                    "창이나 입력 포커스를 확인할 수 없습니다. 화면이 안정되면 $START_GUIDANCE"
                SafetyIssue.INPUT_INSPECTION_TIMEOUT ->
                    "창과 입력 포커스 확인 시간이 초과되었습니다. 화면이 안정되면 $START_GUIDANCE"
                SafetyIssue.TAP_DELIVERY_TIMEOUT ->
                    "탭 전송 시간이 초과되었습니다. 두 앱 상태를 확인한 뒤 $START_GUIDANCE"
                SafetyIssue.TAP_HELD ->
                    "두 앱에 탭을 보내지 않았습니다. 탭할 때는 짧게 눌러 주세요. $START_GUIDANCE"
                else -> "중지 사유를 확인한 뒤 $START_GUIDANCE"
            }
            return "입력 일시 중지 · $guidance"
        }
    }
}

/** Presentation only: never authorizes a connection or dispatch. */
internal fun homeNextStep(permission: Boolean, floating: Boolean, connected: Boolean,
                          phase: InteractionPhase?, display: ThumbUiState?): String = when {
    !permission -> "접근성 권한을 설정해 주세요."
    display?.recovery == InputRecovery.ACCESSIBILITY_SETTINGS -> display.description
    display?.recovery == InputRecovery.WAIT_FOR_ANDROID -> "이전 터치 처리가 끝날 때까지 기다려 주세요."
    display?.recovery == InputRecovery.RETRY_SAME_PAIR -> "현재 상태를 확인한 뒤 $START_GUIDANCE"
    display?.recovery == InputRecovery.RECONNECT_PAIR -> {
        val reconnect = "중지 사유를 해결하고 두 앱을 Android 분할 화면으로 여세요. 플로팅 버튼에서 ‘좌우 선택과 앱 연결’ 또는 ‘상하 선택과 앱 연결’을 눌러 다시 연결하세요."
        if (floating) reconnect else "플로팅 표시를 눌러 버튼을 먼저 열어 주세요. $reconnect"
    }
    !floating -> "플로팅 표시를 눌러 플로팅 버튼을 열어 주세요."
    display?.status == ThumbStatus.CALIBRATING -> "영점 조절을 저장하거나 취소한 뒤 실행할 수 있습니다."
    phase == InteractionPhase.ACTIVE -> "플로팅 버튼의 중지 또는 볼륨 아래 키로 중지할 수 있습니다."
    phase == InteractionPhase.PAUSED -> "입력이 일시 중지되었습니다. 플로팅 버튼에서 상태를 확인하세요."
    !connected -> "두 앱을 분할한 뒤 플로팅 버튼에서 연결하세요."
    else -> "$START_GUIDANCE 반대편 터치 위치가 어긋나면 영점 조절을 선택하세요."
}
