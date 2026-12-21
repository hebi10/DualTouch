package com.hebi.dualtouch.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DragDispatcherTest {
    @Test fun cancelledContactCannotSubmitReplay() {
        val contact = DragDispatcher()
        contact.reject()
        assertTrue(contact.rejected)
        assertFalse(contact.beginReplay())
    }

    @Test fun acceptsOnlyOneReleaseAndNeverRetriesAPartialDispatch() {
        val contact = DragDispatcher()
        assertTrue(contact.beginReplay())
        assertFalse(contact.beginReplay())
        contact.reject()
        assertFalse(contact.beginReplay())
    }
}
