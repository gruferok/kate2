package com.katplus.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [MediaCommandBus] is a process-wide object, so every test leaves the live-VM
 * count back at zero.
 */
class MediaCommandBusTest {

    @Test fun activityRecreate_oldVmClearedAfterNewInit_keepsVmOwnership() {
        MediaCommandBus.onVmCreated() // old VM
        MediaCommandBus.onVmCreated() // new VM's init runs first...
        MediaCommandBus.onVmCleared() // ...then the old VM's onCleared lands
        // A single boolean would read false here and let HeadlessQueueController
        // handle commands alongside the live VM.
        assertTrue(MediaCommandBus.vmHandlesCommands)

        MediaCommandBus.onVmCleared() // task swiped: last VM gone
        assertFalse(MediaCommandBus.vmHandlesCommands)
    }

    @Test fun strayClear_neverGoesNegative() {
        MediaCommandBus.onVmCleared()
        assertFalse(MediaCommandBus.vmHandlesCommands)

        // One create after a stray clear must still register as a live VM.
        MediaCommandBus.onVmCreated()
        assertTrue(MediaCommandBus.vmHandlesCommands)
        MediaCommandBus.onVmCleared()
        assertFalse(MediaCommandBus.vmHandlesCommands)
    }
}
