package com.katplus.app.ui.music

/**
 * K-16: which queue slot a play request should make current.
 *
 * The queue may hold the same track id more than once, so resolving a tap by
 * `indexOfFirst { it.id == trackId }` collapses every duplicate onto its first
 * occurrence (wrong highlight, wrong next/prev math). Any caller that knows
 * the tapped SLOT must pass it as [targetIndex]; id-resolution remains only as
 * the fallback for taps coming from lists that are not the queue (Library,
 * Liked, search), where no slot information exists.
 *
 * Pure and side-effect free so the rules are unit-testable; [MusicViewModel]
 * keeps the queue mutations (setQueueTracks) around it.
 */
object QueueIndexResolver {

    /**
     * @param newQueueIds ids of the incoming queue context, or null to keep the
     *   current queue (queue == null at the call site).
     * @param currentQueueIds ids of the queue currently loaded.
     * @param trackId the track being started (non-null by the time we are called).
     * @param targetIndex the exact slot the user tapped, when known.
     * @return the slot to make current, or null to leave the pointer unchanged
     *   (a track that is not in the current queue at all).
     */
    fun resolve(
        newQueueIds: List<String?>?,
        currentQueueIds: List<String?>,
        trackId: String,
        targetIndex: Int?
    ): Int? {
        if (newQueueIds != null) {
            // New queue context from a screen — fresh slot ids. Prefer the
            // explicit slot; fall back to id-resolution only for taps coming
            // from a non-queue list.
            return targetIndex?.takeIf { it in newQueueIds.indices }
                ?: newQueueIds.indexOfFirst { it == trackId }.coerceAtLeast(0)
        }
        if (targetIndex != null && targetIndex in currentQueueIds.indices) {
            // Explicit slot into the current queue (next/prev/jump) — bypass
            // indexOfFirst so duplicate ids don't collapse.
            return targetIndex
        }
        if (currentQueueIds.isEmpty()) {
            // Caller replaces the queue with just this track.
            return 0
        }
        val idx = currentQueueIds.indexOfFirst { it == trackId }
        return if (idx >= 0) idx else null
    }
}
