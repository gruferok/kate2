package com.katplus.app.data.cache

/**
 * K-09c: a cache "island" — one contiguous span sitting in the middle of a
 * resource — used to pass a plain byte-threshold check and be promoted to
 * `isCached = true` for a track that cannot play offline. The three threshold
 * sites (CacheRecovery, healMistakenlyUncachedOnce, DownloadManager) now ask
 * this validator instead of just summing bytes.
 *
 * Pure Kotlin (no Media3/Android) so the rules are unit-testable on the JVM.
 * The Media3 `CacheSpan` callers map into [Span] with
 * `Span(position, length, file.length())`.
 */
object SpanValidator {

    /**
     * One cached span: where it sits in the resource, its claimed length, and
     * the size of its backing file. SimpleCache keeps one file per span, so
     * the file must hold EXACTLY the span's bytes (the review rule
     * `span.file.length() == span.length`); a null/missing file maps to
     * `fileLength = -1`.
     */
    data class Span(val position: Long, val length: Long, val fileLength: Long)

    /**
     * True when [spans] cover a COMPLETE resource: they start at offset 0,
     * are contiguous (no holes, no islands), each span's backing file really
     * holds its bytes, and — when the authoritative length is known — the sum
     * equals it exactly.
     *
     * @param knownLength content length from cache metadata / HTTP headers;
     *   `null` when unknown (then contiguity-from-0 is the completeness proxy).
     */
    fun isComplete(spans: List<Span>, knownLength: Long? = null): Boolean {
        if (spans.isEmpty()) return false
        if (knownLength != null && knownLength <= 0) return false
        val sorted = spans.sortedBy { it.position }
        var expected = 0L
        var total = 0L
        for (s in sorted) {
            if (s.length <= 0) return false
            // A hole (or an island that doesn't start the file) fails here.
            if (s.position != expected) return false
            // The backing file must actually hold this span's bytes.
            if (s.fileLength != s.length) return false
            expected += s.length
            total += s.length
            if (knownLength != null && total > knownLength) return false
        }
        if (knownLength != null && total != knownLength) return false
        return true
    }

    /** Total bytes covered by [spans] (sum of lengths, validated or not). */
    fun totalBytes(spans: List<Span>): Long = spans.sumOf { it.length }
}
