package com.hebi.dualtouch

import com.hebi.dualtouch.core.InputRecovery
import org.junit.Assert.*
import org.junit.Test

class HomeAccessTest {
    private val ready = HomeAccess(disclosed = true, connected = true, enabled = true)

    @Test fun rotationWithHiddenControlOffersShowBeforeTheGuide() {
        val recovery = InputRecovery.RECONNECT_PAIR
        assertEquals(HomeAction.SHOW, ready.primaryAction(floating = false, recovery))
        assertEquals(HomeAction.GUIDE, ready.secondaryAction(floating = false, recovery))
        assertEquals(HomeAction.GUIDE, ready.primaryAction(floating = true, recovery))
        assertEquals(HomeAction.HIDE, ready.secondaryAction(floating = true, recovery))
    }

    @Test fun hiddenControlCannotBypassAndroidRecovery() {
        assertEquals(HomeAction.WAIT, ready.primaryAction(false, InputRecovery.WAIT_FOR_ANDROID))
        assertEquals(HomeAction.SETTINGS, ready.primaryAction(false, InputRecovery.ACCESSIBILITY_SETTINGS))
        assertNull(ready.secondaryAction(false, InputRecovery.WAIT_FOR_ANDROID))
    }

    @Test fun connectedServiceStillRequiresConsentButDoesNotReopenSettingsAfterwards() {
        val access = HomeAccess(disclosed = false, connected = true, enabled = true)
        assertEquals(HomeAction.CONSENT, access.primaryAction(false, InputRecovery.RECONNECT_PAIR))
        assertNull(access.secondaryAction(false, InputRecovery.RECONNECT_PAIR))
        assertFalse(access.openSettingsAfterConsent)
        assertEquals(HomeAction.SHOW, ready.primaryAction(false, null))
    }

    @Test fun firstSetupRequiresConsentAndManualAndroidSettings() {
        val access = HomeAccess(disclosed = false, connected = false, enabled = false)
        assertEquals(HomeAction.PERMISSION, access.primaryAction(false, null))
        assertTrue(access.openSettingsAfterConsent)
    }

    @Test fun pendingServiceWithoutConsentCannotOfferFloatingOrHideConsentBehindSettings() {
        val access = HomeAccess(disclosed = false, connected = false, enabled = true)
        assertEquals(HomeAction.CONSENT, access.primaryAction(false, null))
        assertFalse(access.ready)
        assertFalse(access.openSettingsAfterConsent)
    }

    @Test fun waitingForAnEnabledServiceIsDistinctFromOffAndCannotShowFloating() {
        val waiting = HomeAccess(disclosed = true, connected = false, enabled = true)
        val off = HomeAccess(disclosed = true, connected = false, enabled = false)
        assertEquals(HomeServiceState.CONNECTING, waiting.serviceState)
        assertEquals(HomeServiceState.OFF, off.serviceState)
        assertFalse(waiting.openSettingsAfterConsent)
        assertEquals(HomeAction.SETTINGS, waiting.primaryAction(false, null))
        assertEquals(HomeAction.PERMISSION, off.primaryAction(false, null))
    }

    @Test fun failedSystemLookupNeverImpliesPermissionOrADisabledService() {
        val unknown = HomeAccess(disclosed = true, connected = false, enabled = null)
        assertEquals(HomeServiceState.UNKNOWN, unknown.serviceState)
        assertEquals(HomeAction.SETTINGS, unknown.primaryAction(false, null))
        assertFalse(unknown.ready)
    }
}
