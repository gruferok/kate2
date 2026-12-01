package com.katplus.app.service

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Test

class HeadlessQueueLogicTest {

    @Test fun autoEnd_repeatOne_replaysCurrent() {
        assertEquals(2, HeadlessQueueLogic.nextIndex(
            size = 5, current = 2, repeatMode = Player.REPEAT_MODE_ONE,
            shuffle = false, manual = false))
    }

    @Test fun manualNext_repeatOne_breaksOutOfLoop() {
        assertEquals(3, HeadlessQueueLogic.nextIndex(
            size = 5, current = 2, repeatMode = Player.REPEAT_MODE_ONE,
            shuffle = false, manual = true))
    }

    @Test fun advancesWithinBounds() {
        assertEquals(1, HeadlessQueueLogic.nextIndex(
            size = 3, current = 0, repeatMode = Player.REPEAT_MODE_OFF,
            shuffle = false, manual = false))
    }

    @Test fun endOfQueue_repeatAll_wrapsToHead() {
        assertEquals(0, HeadlessQueueLogic.nextIndex(
            size = 3, current = 2, repeatMode = Player.REPEAT_MODE_ALL,
            shuffle = false, manual = false))
    }

    @Test fun endOfQueue_repeatOff_parks() {
        assertEquals(-1, HeadlessQueueLogic.nextIndex(
            size = 3, current = 2, repeatMode = Player.REPEAT_MODE_OFF,
            shuffle = false, manual = false))
        assertEquals(-1, HeadlessQueueLogic.nextIndex(
            size = 3, current = 2, repeatMode = Player.REPEAT_MODE_OFF,
            shuffle = false, manual = true))
    }

    @Test fun manualNext_singleTrack_repeatOne_restarts() {
        assertEquals(0, HeadlessQueueLogic.nextIndex(
            size = 1, current = 0, repeatMode = Player.REPEAT_MODE_ONE,
            shuffle = false, manual = true))
    }

    @Test fun autoEnd_singleTrack_repeatOff_parks() {
        assertEquals(-1, HeadlessQueueLogic.nextIndex(
            size = 1, current = 0, repeatMode = Player.REPEAT_MODE_OFF,
            shuffle = false, manual = false))
    }

    @Test fun shuffle_neverPicksCurrent() {
        // Deterministic "random" that yields current first, then another slot —
        // the loop must reject the first pick.
        var calls = 0
        val idx = HeadlessQueueLogic.nextIndex(
            size = 4, current = 1, repeatMode = Player.REPEAT_MODE_OFF,
            shuffle = true, manual = true,
            randomIndex = { if (calls++ == 0) 1 else 3 })
        assertEquals(3, idx)
        assertEquals(2, calls)
    }

    @Test fun shuffle_allPicksSkippable_boundedToQueueSize() {
        // K-38: every draw yields the excluded current slot (the "queue of all
        // unavailable tracks"). The loop must stop after exactly `size` attempts
        // and fall back to the deterministic next slot — never spin forever.
        var calls = 0
        val idx = HeadlessQueueLogic.nextIndex(
            size = 4, current = 1, repeatMode = Player.REPEAT_MODE_OFF,
            shuffle = true, manual = true,
            randomIndex = { calls++; 1 })
        assertEquals(2, idx) // (1 + 1) % 4
        assertEquals(4, calls)
    }

    @Test fun emptyQueue_parks() {
        assertEquals(-1, HeadlessQueueLogic.nextIndex(
            size = 0, current = 0, repeatMode = Player.REPEAT_MODE_ALL,
            shuffle = false, manual = true))
    }

    @Test fun previous_midQueue_stepsBack() {
        assertEquals(1, HeadlessQueueLogic.previousIndex(
            size = 3, current = 2, repeatMode = Player.REPEAT_MODE_OFF))
    }

    @Test fun previous_atHead_repeatAll_wrapsToTail() {
        assertEquals(2, HeadlessQueueLogic.previousIndex(
            size = 3, current = 0, repeatMode = Player.REPEAT_MODE_ALL))
    }

    @Test fun previous_atHead_repeatOff_restartsCurrent() {
        assertEquals(-1, HeadlessQueueLogic.previousIndex(
            size = 3, current = 0, repeatMode = Player.REPEAT_MODE_OFF))
    }
}
