package com.hebi.dualtouch.core

/** Absence of a timer is not permission to start an inactive service. */
internal sealed class RunSession(val endsAt: Long?) {
    object Off : RunSession(0L)
    private class Unlimited : RunSession(null)
    private class Timed(deadline: Long) : RunSession(deadline)

    val displayDeadline get() = endsAt ?: -1L

    fun active(now: Long) = this !== Off && (endsAt == null || now < endsAt)

    fun permission(eligible: Boolean, now: Long): DispatchPermission = when {
        !eligible || this === Off -> DispatchPermission.BLOCKED
        !active(now) -> DispatchPermission.EXPIRED
        else -> DispatchPermission.ALLOWED
    }

    companion object {
        fun start(now: Long, seconds: Int): RunSession =
            if (seconds == 0) Unlimited() else Timed(now + seconds * 1000L)
    }
}
