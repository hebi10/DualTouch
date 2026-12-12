package com.hebi.dualtouch.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayUpdatePolicyTest {
    @Test fun offersOnlyInSafeHome() {
        assertNull(updatePrompt(UpdatePhase.UNAVAILABLE, true, false, false))
        assertNull(updatePrompt(UpdatePhase.DOWNLOADING, true, false, false))
        assertNull(updatePrompt(UpdatePhase.FLEXIBLE, false, false, false))
        assertEquals(UpdatePrompt.DOWNLOAD, updatePrompt(UpdatePhase.FLEXIBLE, true, false, false))
        assertEquals(UpdatePrompt.STORE, updatePrompt(UpdatePhase.STORE_ONLY, true, false, false))
    }

    @Test fun completedDownloadStillPromptsAfterOfferWasDeferred() {
        assertNull(updatePrompt(UpdatePhase.FLEXIBLE, true, true, false))
        assertEquals(UpdatePrompt.INSTALL, updatePrompt(UpdatePhase.DOWNLOADED, true, true, false))
        assertNull(updatePrompt(UpdatePhase.DOWNLOADED, true, true, true))
        assertNull(updatePrompt(UpdatePhase.DOWNLOADED, false, false, false))
    }

    @Test fun retriesStillRespectSafeHomeAndDownloadedPriority() {
        assertEquals(UpdatePrompt.RETRY, updatePrompt(UpdatePhase.UNAVAILABLE, true, true, false, true))
        assertNull(updatePrompt(UpdatePhase.DOWNLOADING, true, true, false, true))
        assertNull(updatePrompt(UpdatePhase.STORE_ONLY, false, true, false, true))
        assertEquals(UpdatePrompt.INSTALL, updatePrompt(UpdatePhase.DOWNLOADED, true, true, false, true))
    }
}
