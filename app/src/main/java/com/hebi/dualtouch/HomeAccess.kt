package com.hebi.dualtouch

import com.hebi.dualtouch.core.InputRecovery

internal enum class HomeAction(val title: String) {
    PERMISSION("접근성 권한 설정"),
    CONSENT("접근성 사용 동의"),
    SETTINGS("시스템 접근성 설정"),
    WAIT("이전 터치 종료 대기"),
    GUIDE("분할 화면 연결 안내"),
    SHOW("플로팅 표시"),
    HIDE("플로팅 숨기기"),
}

internal enum class HomeServiceState { OFF, CONNECTING, CONNECTED, UNKNOWN }

internal class HomeAccess(val disclosed: Boolean, connected: Boolean, enabled: Boolean?) {
    // Android may list the service as enabled before onServiceConnected runs.
    // Only a live connection and current in-app consent can enable the control.
    val ready = disclosed && connected
    val serviceState = when {
        connected -> HomeServiceState.CONNECTED
        enabled == true -> HomeServiceState.CONNECTING
        enabled == false -> HomeServiceState.OFF
        else -> HomeServiceState.UNKNOWN
    }
    val openSettingsAfterConsent = serviceState == HomeServiceState.OFF || serviceState == HomeServiceState.UNKNOWN
    val needsConsentOnly = !disclosed && !openSettingsAfterConsent

    fun primaryAction(floating: Boolean, recovery: InputRecovery?): HomeAction = when {
        needsConsentOnly -> HomeAction.CONSENT
        disclosed && !ready && serviceState != HomeServiceState.OFF -> HomeAction.SETTINGS
        !ready -> HomeAction.PERMISSION
        recovery == InputRecovery.ACCESSIBILITY_SETTINGS -> HomeAction.SETTINGS
        recovery == InputRecovery.WAIT_FOR_ANDROID -> HomeAction.WAIT
        !floating -> HomeAction.SHOW
        recovery == InputRecovery.RECONNECT_PAIR -> HomeAction.GUIDE
        else -> HomeAction.HIDE
    }

    fun secondaryAction(floating: Boolean, recovery: InputRecovery?): HomeAction? =
        if (ready && recovery == InputRecovery.RECONNECT_PAIR) {
            if (floating) HomeAction.HIDE else HomeAction.GUIDE
        } else null
}
