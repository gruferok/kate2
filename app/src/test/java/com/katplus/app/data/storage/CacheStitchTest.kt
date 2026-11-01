package com.katplus.app.data.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K-09a / K-09b: spans may only be concatenated when they tile the stream and
 * every backing file is at least as long as declared.
 */
class CacheStitchTest {

    private fun span(position: Long, length: Long, fileLength: Long? = length) =
        CacheStitch.Span(position, length, fileLength)

    @Test
    fun `single full span is complete`() {
        val plan = CacheStitch.plan(listOf(span(0, 1_000_000)))
        assertTrue(plan.complete)
        assertEquals(1_000_000L, plan.totalBytes)
        assertEquals("ok", plan.describe())
    }

    @Test
    fun `two adjacent spans are complete`() {
        val plan = CacheStitch.plan(listOf(span(0, 400), span(400, 600)))
        assertTrue(plan.complete)
        assertEquals(1_000L, plan.totalBytes)
    }

    @Test
    fun `spans given out of order are sorted before the check`() {
        val plan = CacheStitch.plan(listOf(span(400, 600), span(0, 400)))
        assertTrue(plan.complete)
        assertTrue(plan.contiguous)
    }

    @Test
    fun `a hole makes the plan incomplete`() {
        // 0..400 and 900..1000 — bytes 400..900 were never downloaded.
        val plan = CacheStitch.plan(listOf(span(0, 400), span(900, 100)))
        assertFalse(plan.complete)
        assertFalse(plan.contiguous)
        assertEquals(CacheStitch.Discontinuity.GAP, plan.discontinuity)
        assertEquals(400L, plan.discontinuityAt)
        assertEquals("gap at byte 400", plan.describe())
        // Sum of lengths is still 500 — the size check alone would have passed.
        assertEquals(500L, plan.totalBytes)
    }

    @Test
    fun `overlapping spans are rejected instead of duplicated`() {
        val plan = CacheStitch.plan(listOf(span(0, 500), span(400, 600)))
        assertFalse(plan.complete)
        assertEquals(CacheStitch.Discontinuity.OVERLAP, plan.discontinuity)
        assertEquals(400L, plan.discontinuityAt)
    }

    @Test
    fun `spans not starting at zero are rejected`() {
        val plan = CacheStitch.plan(listOf(span(1_024, 512)))
        assertFalse(plan.complete)
        assertFalse(plan.startsAtZero)
        assertEquals(1_024L, plan.discontinuityAt)
        assertEquals("first span at 1024 instead of 0", plan.describe())
    }

    @Test
    fun `a span without a backing file is rejected`() {
        val plan = CacheStitch.plan(listOf(span(0, 400, fileLength = null), span(400, 600)))
        assertFalse(plan.complete)
        assertEquals(1, plan.missingFiles)
        assertTrue(plan.describe().contains("without a backing file"))
    }

    @Test
    fun `a truncated backing file is rejected`() {
        // Index says 0..1000, disk only kept 700 bytes (K-09b).
        val plan = CacheStitch.plan(listOf(span(0, 1_000, fileLength = 700)))
        assertFalse(plan.complete)
        assertEquals(1, plan.shortFiles)
        assertTrue(plan.describe().contains("shorter than declared"))
    }

    @Test
    fun `a backing file longer than declared is still accepted`() {
        // Cache files are usually padded to a block boundary; extra tail bytes
        // are not a data-loss signal, the declared range is what we copy.
        val plan = CacheStitch.plan(listOf(span(0, 1_000, fileLength = 1_024)))
        assertTrue(plan.complete)
    }

    @Test
    fun `empty span list has no bytes and is not complete`() {
        val plan = CacheStitch.plan(emptyList())
        assertFalse(plan.complete)
        assertEquals(0L, plan.totalBytes)
        assertEquals("no bytes", plan.describe())
    }

    @Test
    fun `zero length span is not complete`() {
        val plan = CacheStitch.plan(listOf(span(0, 0)))
        assertFalse(plan.complete)
        assertEquals("no bytes", plan.describe())
    }

    @Test
    fun `accepts requires a published file of exactly the planned size`() {
        val plan = CacheStitch.plan(listOf(span(0, 400), span(400, 600)))
        assertTrue(CacheStitch.accepts(plan, 1_000))
        assertFalse(CacheStitch.accepts(plan, 999))
        assertFalse(CacheStitch.accepts(plan, 1_001))
        // Even the right size is not enough when the spans had a hole.
        val holed = CacheStitch.plan(listOf(span(0, 400), span(900, 100)))
        assertFalse(CacheStitch.accepts(holed, holed.totalBytes))
    }
}
