package com.katplus.app.data.repository

/**
 * Loop control for VK's offset-paged list endpoints (`audio.get`,
 * `audio.getPlaylists`).
 *
 * Extracted as pure logic because both truncation bugs we've shipped so far
 * lived exactly here, and neither was visible without a >1-page account:
 *
 *  - advancing the offset by the REQUESTED page size instead of the RECEIVED
 *    item count, which skips items whenever VK hands back a smaller page than
 *    we asked for (it clamps `count` per endpoint and drops filtered items);
 *  - treating any short page as end-of-list, which cuts the tail off in that
 *    same "server gave us less than we asked" case.
 *
 * The reported total (`count` in the response envelope) is authoritative when
 * VK sends it; a short page only means end-of-list when it doesn't.
 */
object PageCursor {

    /**
     * @param consumed  items received so far == the offset for the NEXT request
     * @param received  items in the page we just parsed (before de-duplication)
     * @param added     items that page actually contributed; 0 means the server
     *                  is ignoring our offset, so stop instead of looping
     * @param pageSize  the `count` we asked for
     * @param reportedTotal VK's `count` envelope field, null when absent
     * @param hardCap   absolute ceiling on items, a runaway guard
     */
    fun shouldContinue(
        consumed: Int,
        received: Int,
        added: Int,
        pageSize: Int,
        reportedTotal: Int?,
        hardCap: Int
    ): Boolean {
        if (added <= 0) return false
        if (consumed >= hardCap) return false
        if (reportedTotal != null) return consumed < reportedTotal
        // No total to compare against: a short page is the only end signal.
        return received >= pageSize
    }

    /**
     * Whether a sweep that stopped on [shouldContinue] (no page FAILED — that
     * case is incomplete by definition) saw the whole list, i.e. whether the
     * result may drive deletes.
     *
     * Below [hardCap] every stop is VK's own end signal: total reached, a short
     * page without a total, or an empty page. The empty page is trusted even
     * when `count` claims more — VK's total includes deleted/hidden items it
     * never hands out, so treating that stop as "partial" would block every
     * prune and playlist reset for such accounts forever. Only the cap is our
     * cut, and it is complete only if VK's total confirms nothing lay beyond it.
     */
    fun sweepComplete(consumed: Int, reportedTotal: Int?, hardCap: Int): Boolean {
        if (consumed < hardCap) return true
        return reportedTotal != null && consumed >= reportedTotal
    }
}
