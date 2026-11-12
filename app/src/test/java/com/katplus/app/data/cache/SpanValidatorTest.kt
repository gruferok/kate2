package com.katplus.app.data.cache

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpanValidatorTest {

    /** SimpleCache model: one file per span holding exactly its bytes. */
    private fun span(pos: Long, len: Long, fileLen: Long = len) = SpanValidator.Span(pos, len, fileLen)

    @Test fun complete_single_span_from_zero() {
        assertTrue(SpanValidator.isComplete(listOf(span(0, 5_000_000))))
    }

    @Test fun complete_contiguous_spans() {
        assertTrue(SpanValidator.isComplete(listOf(span(0, 300), span(300, 700))))
    }

    @Test fun island_inside_a_bigger_resource_is_not_complete() {
        // K-09c / test-plan T11: a 300 KiB island inside a 5 MiB resource must
        // NOT read as a whole cached track.
        assertFalse(SpanValidator.isComplete(listOf(span(100_000, 307_200))))
    }

    @Test fun hole_between_spans_is_not_complete() {
        assertFalse(SpanValidator.isComplete(listOf(span(0, 100), span(200, 100))))
    }

    @Test fun truncated_backing_file_is_not_complete() {
        assertFalse(SpanValidator.isComplete(listOf(span(0, 500, fileLen = 400))))
    }

    @Test fun missing_backing_file_is_not_complete() {
        assertFalse(SpanValidator.isComplete(listOf(span(0, 500, fileLen = -1))))
    }

    @Test fun known_length_must_match_exactly() {
        val spans = listOf(span(0, 300), span(300, 700))
        assertTrue(SpanValidator.isComplete(spans, knownLength = 1_000))
        assertFalse(SpanValidator.isComplete(spans, knownLength = 1_001))
        assertFalse(SpanValidator.isComplete(spans, knownLength = 999))
    }

    @Test fun oversized_spans_fail_a_known_length() {
        assertFalse(SpanValidator.isComplete(listOf(span(0, 2_000)), knownLength = 1_000))
    }

    @Test fun empty_or_degenerate_spans_are_not_complete() {
        assertFalse(SpanValidator.isComplete(emptyList()))
        assertFalse(SpanValidator.isComplete(listOf(span(0, 0))))
        assertFalse(SpanValidator.isComplete(listOf(span(0, -5))))
        assertFalse(SpanValidator.isComplete(listOf(span(0, 10)), knownLength = 0))
    }

    @Test fun total_bytes_sums_lengths() {
        assertTrue(SpanValidator.totalBytes(listOf(span(0, 300), span(300, 700))) == 1_000L)
    }
}
