package com.hebi.dualtouch.core

import kotlin.math.abs

internal enum class DispatchPermission {
    ALLOWED,
    BLOCKED,
    EXPIRED;

    companion object {
        fun resolve(eligible: Boolean, deadline: Long, now: Long): DispatchPermission = when {
            !eligible || deadline <= 0L -> BLOCKED
            now >= deadline -> EXPIRED
            else -> ALLOWED
        }
    }
}

internal enum class TapProgress(val interruptionNotice: String) {
    CHECKING_DIRECT("직접 탭을 보내지 않았습니다."),
    DIRECT_SUBMITTED("직접 탭 결과를 확인해 주세요. 자동 탭은 보내지 않았습니다."),
    DIRECT_COMPLETED("직접 탭 전송은 끝났습니다. 자동 탭은 보내지 않았습니다."),
    REPLICA_SUBMITTED("직접 탭 전송은 끝났습니다. 자동 탭 결과는 상대 앱에서 확인해 주세요."),
}

internal data class TapStart(
    val point: TapPoint,
    val downTime: Long,
    val eventTime: Long,
) {
    fun accepts(current: TapPoint, currentDownTime: Long, currentEventTime: Long,
                touchSlop: Int, maxDurationMs: Long): Boolean =
        currentDownTime == downTime && currentEventTime >= eventTime &&
            currentEventTime - downTime <= maxDurationMs &&
            abs(current.x - point.x) <= touchSlop && abs(current.y - point.y) <= touchSlop
}

/** A stopped logical session does not release an Android gesture still in flight. */
internal class GestureFlight {
    private var nextId = 0L
    private var currentId: Long? = null
    var expired = false
        private set
    val pending: Boolean get() = currentId != null
    val blockingIssue: SafetyIssue?
        get() = when {
            expired -> SafetyIssue.INPUT_RECOVERY_REQUIRED
            pending -> SafetyIssue.INPUT_FINISHING
            else -> null
        }

    fun begin(): Long? {
        if (pending) return null
        expired = false
        nextId += 1
        currentId = nextId
        return nextId
    }

    fun complete(id: Long): Boolean {
        if (id != currentId) return false
        currentId = null
        expired = false
        return true
    }

    fun expire(id: Long): Boolean {
        if (id != currentId || expired) return false
        expired = true
        return true
    }

    fun reset() {
        currentId = null
        expired = false
    }
}
