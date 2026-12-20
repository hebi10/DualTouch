package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class RunSessionTest {
    @Test fun aStoppedSessionCannotBeConfusedWithUnlimited() {
        assertEquals(DispatchPermission.BLOCKED, RunSession.Off.permission(true, 0))
        val unlimited = RunSession.start(100, 0)
        assertNull(unlimited.endsAt)
        for (at in listOf(100L, 21_000L, 1_800_000L, Long.MAX_VALUE - 1)) {
            assertEquals(DispatchPermission.ALLOWED, unlimited.permission(true, at))
        }
        assertEquals(DispatchPermission.BLOCKED, unlimited.permission(false, 125))
    }

    @Test fun oldAlarmsAndLateSubmissionsDoNotAffectRestart() {
        for (seconds in listOf(20, 60, 300, 600)) {
            val a = RunSession.start(100, seconds)
            val end = 100 + 1000L * seconds
            assertEquals(end, a.endsAt)
            assertTrue(a.active(end - 1))
            assertEquals(DispatchPermission.EXPIRED, a.permission(true, end))
            assertFalse(RunSession.start(100, seconds) === a)
            assertTrue(RunSession.start(100, 0).active(end))
        }
    }

    @Test fun perTapTimeoutSurvivesAnUnlimitedSession() {
        val g = DispatchGeneration()
        val budget = DispatchBudget(1, 500)
        assertEquals(ReplicaStep.TIMEOUT, budget.replicaStep(g, g.current(), null, 501, 1, false))
    }
}
