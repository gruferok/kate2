package com.katplus.app.data.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the two truncation bugs: a short page treated as
 * end-of-list, and the offset advancing by the requested size instead of the
 * received one.
 */
class PageCursorTest {

    private fun cont(
        consumed: Int,
        received: Int,
        added: Int = received,
        pageSize: Int = 100,
        reportedTotal: Int? = null,
        hardCap: Int = 2_000
    ) = PageCursor.shouldContinue(consumed, received, added, pageSize, reportedTotal, hardCap)

    @Test
    fun `full page with more remaining keeps going`() {
        assertTrue(cont(consumed = 100, received = 100, reportedTotal = 250))
    }

    @Test
    fun `short page keeps going while the reported total says there is more`() {
        // The old rule broke here: VK clamped the page to 100 while we asked for
        // 200, and everything past the first page was silently dropped.
        assertTrue(cont(consumed = 100, received = 100, pageSize = 200, reportedTotal = 250))
    }

    @Test
    fun `stops once the reported total is reached`() {
        assertFalse(cont(consumed = 250, received = 50, reportedTotal = 250))
    }

    @Test
    fun `stops when the total is overshot`() {
        assertFalse(cont(consumed = 260, received = 60, reportedTotal = 250))
    }

    @Test
    fun `without a total a short page is the end`() {
        assertFalse(cont(consumed = 40, received = 40, reportedTotal = null))
    }

    @Test
    fun `without a total a full page keeps going`() {
        assertTrue(cont(consumed = 100, received = 100, reportedTotal = null))
    }

    @Test
    fun `empty page stops even when the total claims more`() {
        // VK reports more than it will actually hand out (deleted/hidden items).
        assertFalse(cont(consumed = 180, received = 0, reportedTotal = 250))
    }

    @Test
    fun `page of pure duplicates stops the loop`() {
        // Server ignoring our offset: items keep arriving but nothing is new.
        assertFalse(cont(consumed = 200, received = 100, added = 0, reportedTotal = 250))
    }

    @Test
    fun `hard cap wins over the reported total`() {
        assertFalse(cont(consumed = 2_000, received = 100, reportedTotal = 10_000, hardCap = 2_000))
    }

    @Test
    fun `first page of a single-page list stops`() {
        assertFalse(cont(consumed = 7, received = 7, reportedTotal = 7))
    }

    // ── sweepComplete: may a finished sweep drive deletes? ──────────────────

    @Test
    fun `sweep that reached the total is complete`() {
        assertTrue(PageCursor.sweepComplete(consumed = 250, reportedTotal = 250, hardCap = 10_000))
    }

    @Test
    fun `sweep ended by a short page without a total is complete`() {
        assertTrue(PageCursor.sweepComplete(consumed = 40, reportedTotal = null, hardCap = 10_000))
    }

    @Test
    fun `sweep ended by an empty page below the total is complete`() {
        // VK's count includes hidden items it never returns; the empty page is
        // its end signal. Calling this partial would block pruning forever.
        assertTrue(PageCursor.sweepComplete(consumed = 180, reportedTotal = 250, hardCap = 10_000))
    }

    @Test
    fun `sweep cut by the hard cap below the total is partial`() {
        assertFalse(PageCursor.sweepComplete(consumed = 10_000, reportedTotal = 12_345, hardCap = 10_000))
    }

    @Test
    fun `sweep cut by the hard cap without a total is partial`() {
        assertFalse(PageCursor.sweepComplete(consumed = 10_000, reportedTotal = null, hardCap = 10_000))
    }

    @Test
    fun `list exactly as long as the hard cap is complete`() {
        assertTrue(PageCursor.sweepComplete(consumed = 10_000, reportedTotal = 10_000, hardCap = 10_000))
    }
}
