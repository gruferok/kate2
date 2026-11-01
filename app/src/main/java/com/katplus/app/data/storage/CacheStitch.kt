package com.katplus.app.data.storage

/**
 * K-09a / K-09b — "may these cache spans be concatenated into one file?".
 *
 * ExoPlayer's `Cache` keeps one `CacheSpan` per contiguous byte range. A track
 * downloaded progressively in one go yields a single span `0..len`; an
 * interrupted-then-resumed download yields two spans with a **hole** between
 * them (the bytes in the hole were never fetched), and a half-written span can
 * be **shorter than the length it declares** (the cache index recorded the full
 * range, the file on disk is truncated).
 *
 * The pre-K-09 code just sorted the spans and copied them into one file:
 *
 * * with a hole the concatenation is silently a *different* byte stream — every
 *   byte after the hole sits at the wrong offset, so the "recovered" file is a
 *   corrupt track that still looks plausible by size;
 * * with a truncated span the output is simply shorter than declared — and
 *   `movePoolFile` then deleted the source spans (`removeSpan`) *before* any
 *   validation, i.e. it destroyed the only copy of the bytes it had just failed
 *   to reassemble.
 *
 * This object is the pure decision both call sites now share. Inputs are plain
 * values (no `media3` types) so the table is unit-testable on a JVM.
 */
object CacheStitch {

    /**
     * One cached range as seen by the caller.
     *
     * @param position first byte offset of the range in the media stream
     * @param length declared length of the range
     * @param fileLength actual size of the backing file, or `null` if the
     *   `CacheSpan` carries no file at all (`span.file == null`)
     */
    data class Span(val position: Long, val length: Long, val fileLength: Long?)

    /** How the first discontinuity looked, for logging. */
    enum class Discontinuity { NONE, GAP, OVERLAP }

    data class Plan(
        /** Expected size of a correct concatenation, i.e. the sum of lengths. */
        val totalBytes: Long,
        /** Every span after the first starts exactly where the previous one ended. */
        val contiguous: Boolean,
        /** Spans do not start at byte 0 (or the list is empty). */
        val startsAtZero: Boolean,
        val discontinuity: Discontinuity,
        /** Position where the first discontinuity was seen, or -1. */
        val discontinuityAt: Long,
        /** Spans whose `span.file` is null. */
        val missingFiles: Int,
        /** Spans whose backing file is smaller than the declared length. */
        val shortFiles: Int
    ) {
        /** True only when the spans can be concatenated byte-exactly. */
        val complete: Boolean
            get() = totalBytes > 0 &&
                startsAtZero &&
                contiguous &&
                missingFiles == 0 &&
                shortFiles == 0

        /** One-line reason for the log, or "ok". */
        fun describe(): String = when {
            totalBytes <= 0 -> "no bytes"
            !startsAtZero -> "first span at $discontinuityAt instead of 0"
            !contiguous -> when (discontinuity) {
                Discontinuity.GAP -> "gap at byte $discontinuityAt"
                Discontinuity.OVERLAP -> "overlapping spans at byte $discontinuityAt"
                Discontinuity.NONE -> "non-contiguous spans"
            }
            missingFiles > 0 -> "$missingFiles span(s) without a backing file"
            shortFiles > 0 -> "$shortFiles span(s) shorter than declared"
            else -> "ok"
        }
    }

    /**
     * Decide whether [spans] (in any order) tile `[0, totalBytes)` exactly.
     *
     * Sorting is stable by position, so two spans claiming the same offset keep
     * their input order and are reported as an overlap rather than merged.
     */
    fun plan(spans: List<Span>): Plan {
        val total = spans.sumOf { it.length }
        if (spans.isEmpty()) {
            return Plan(total, contiguous = false, startsAtZero = false,
                discontinuity = Discontinuity.NONE, discontinuityAt = -1,
                missingFiles = 0, shortFiles = 0)
        }
        val sorted = spans.sortedBy { it.position }
        val startsAtZero = sorted.first().position == 0L
        var contiguous = startsAtZero
        var kind = if (startsAtZero) Discontinuity.NONE else Discontinuity.GAP
        var at = if (startsAtZero) -1L else sorted.first().position
        var expected = sorted.first().position
        for (span in sorted) {
            if (span.position != expected) {
                contiguous = false
                if (at < 0) {
                    at = if (span.position > expected) expected else span.position
                    kind = if (span.position > expected) Discontinuity.GAP else Discontinuity.OVERLAP
                }
            }
            expected = maxOf(expected, span.position) + span.length
        }
        var missing = 0
        var short = 0
        for (span in spans) {
            val len = span.fileLength
            if (len == null) missing++ else if (len < span.length) short++
        }
        return Plan(
            totalBytes = total,
            contiguous = contiguous,
            startsAtZero = startsAtZero,
            discontinuity = kind,
            discontinuityAt = at,
            missingFiles = missing,
            shortFiles = short
        )
    }

    /**
     * Whether a published artifact of [publishedBytes] is a faithful copy of the
     * plan. Call this *before* deleting source spans: a rename/copy can be cut
     * short by ENOSPC without raising.
     */
    fun accepts(plan: Plan, publishedBytes: Long): Boolean =
        plan.complete && publishedBytes == plan.totalBytes
}
