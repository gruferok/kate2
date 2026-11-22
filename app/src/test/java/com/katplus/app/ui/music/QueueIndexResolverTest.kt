package com.katplus.app.ui.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * K-16: the queue may hold the same id twice; an explicit slot must win over
 * `indexOfFirst`-style id resolution, or duplicates collapse onto the first
 * occurrence (wrong highlight, wrong next/prev math).
 */
class QueueIndexResolverTest {

    private val dupQueue = listOf("a", "b", "a", "c") // "a" at slots 0 and 2

    @Test fun explicitSlotWinsOnDuplicatesInNewQueue() {
        assertEquals(
            2,
            QueueIndexResolver.resolve(dupQueue, emptyList(), trackId = "a", targetIndex = 2)
        )
        assertEquals(
            0,
            QueueIndexResolver.resolve(dupQueue, emptyList(), trackId = "a", targetIndex = 0)
        )
    }

    @Test fun withoutTargetIndexDuplicatesFallBackToFirstOccurrence() {
        assertEquals(
            0,
            QueueIndexResolver.resolve(dupQueue, emptyList(), trackId = "a", targetIndex = null)
        )
    }

    @Test fun outOfRangeTargetIndexFallsBackToIdResolution() {
        assertEquals(
            1,
            QueueIndexResolver.resolve(dupQueue, emptyList(), trackId = "b", targetIndex = 99)
        )
    }

    @Test fun newQueueUnknownTrackStartsAtZero() {
        assertEquals(
            0,
            QueueIndexResolver.resolve(listOf("x", "y"), emptyList(), trackId = "zzz", targetIndex = null)
        )
    }

    @Test fun explicitSlotWinsOnDuplicatesInCurrentQueue() {
        assertEquals(
            2,
            QueueIndexResolver.resolve(null, dupQueue, trackId = "a", targetIndex = 2)
        )
    }

    @Test fun currentQueueWithoutSlotResolvesById() {
        assertEquals(
            1,
            QueueIndexResolver.resolve(null, dupQueue, trackId = "b", targetIndex = null)
        )
    }

    @Test fun emptyCurrentQueueStartsSingleTrackAtZero() {
        assertEquals(0, QueueIndexResolver.resolve(null, emptyList(), trackId = "a", targetIndex = null))
    }

    @Test fun trackNotInCurrentQueueKeepsPointer() {
        assertNull(QueueIndexResolver.resolve(null, dupQueue, trackId = "zzz", targetIndex = null))
    }

    @Test fun negativeTargetIndexIsIgnored() {
        assertEquals(
            1,
            QueueIndexResolver.resolve(null, dupQueue, trackId = "b", targetIndex = -1)
        )
    }
}
