package com.katplus.app.ui.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RepeatMirrorTest {

    private val ALL = 1
    private val ONE = 2

    @Test fun external_all_is_mirrored_and_echo_dropped() {
        val m = RepeatMirror()
        // BT head unit sets ALL on the player.
        val d1 = m.onPlayerRepeatChanged(ALL)
        assertEquals(ALL, d1.mirrorValue)
        assertTrue(d1.forcePlayerOff)
        // Our forced write echoes OFF — must NOT clobber the mirrored ALL (K-17).
        val d2 = m.onPlayerRepeatChanged(RepeatMirror.PLAYER_OFF)
        assertNull(d2.mirrorValue)
        assertFalse(d2.forcePlayerOff)
    }

    @Test fun external_one_survives_double_echo_cycle() {
        val m = RepeatMirror()
        m.onPlayerRepeatChanged(ALL)
        m.onPlayerRepeatChanged(RepeatMirror.PLAYER_OFF)
        val d = m.onPlayerRepeatChanged(ONE)
        assertEquals(ONE, d.mirrorValue)
        assertTrue(d.forcePlayerOff)
        val echo = m.onPlayerRepeatChanged(RepeatMirror.PLAYER_OFF)
        assertNull(echo.mirrorValue)
    }

    @Test fun external_off_is_mirrored() {
        val m = RepeatMirror()
        val d = m.onPlayerRepeatChanged(RepeatMirror.PLAYER_OFF)
        assertEquals(RepeatMirror.PLAYER_OFF, d.mirrorValue)
        assertFalse(d.forcePlayerOff)
    }

    @Test fun interleaved_external_change_racing_our_write_is_still_mirrored() {
        val m = RepeatMirror()
        m.onPlayerRepeatChanged(ALL)          // mirror ALL, arm echo, write OFF
        val raced = m.onPlayerRepeatChanged(ONE)  // external ONE before the echo
        assertEquals(ONE, raced.mirrorValue)      // not swallowed by the armed echo
        assertTrue(raced.forcePlayerOff)
        val echo = m.onPlayerRepeatChanged(RepeatMirror.PLAYER_OFF)
        assertNull(echo.mirrorValue)              // the second echo still dropped
    }

    @Test fun stray_off_without_pending_echo_is_mirrored() {
        // A flag leak can't swallow later genuine events: with no echo armed,
        // OFF is a real external value and must land in the flow.
        val m = RepeatMirror()
        val d = m.onPlayerRepeatChanged(RepeatMirror.PLAYER_OFF)
        assertEquals(RepeatMirror.PLAYER_OFF, d.mirrorValue)
    }
}
