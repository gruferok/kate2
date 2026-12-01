package com.katplus.app.data.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class VkRetryPolicyTest {

    @Test fun read_methods_are_idempotent() {
        assertTrue(VkRetryPolicy.isIdempotent("audio.get"))
        assertTrue(VkRetryPolicy.isIdempotent("audio.getById"))
        assertTrue(VkRetryPolicy.isIdempotent("audio.search"))
        assertTrue(VkRetryPolicy.isIdempotent("users.get"))
    }

    @Test fun mutating_methods_are_not_idempotent() {
        assertFalse(VkRetryPolicy.isIdempotent("audio.add"))
        assertFalse(VkRetryPolicy.isIdempotent("audio.delete"))
        assertFalse(VkRetryPolicy.isIdempotent("audio.add_to_playlist"))
        assertFalse(VkRetryPolicy.isIdempotent("audio.removeFromPlaylist"))
        assertFalse(VkRetryPolicy.isIdempotent("audio.reorder"))
        assertFalse(VkRetryPolicy.isIdempotent("audio.createPlaylist"))
        assertFalse(VkRetryPolicy.isIdempotent("audio.deletePlaylist"))
    }

    @Test fun business_errors_are_never_retried() {
        // K-19/K-20: auth 5, captcha 14, access denied 15, bad params 100 —
        // a retry cannot fix these and would double-execute mutations.
        for (code in listOf(5, 14, 15, 100)) {
            assertTrue("code $code must be fatal", VkRetryPolicy.isFatalVkCode(code))
            val e = VkApiError.Other(code, "boom")
            assertFalse(VkRetryPolicy.shouldRetry("audio.get", e, attempt = 1, maxAttempts = 3))
        }
        assertFalse(VkRetryPolicy.shouldRetry(
            "audio.get", VkApiError.TokenInvalid("t"), attempt = 1, maxAttempts = 3))
        assertFalse(VkRetryPolicy.shouldRetry(
            "audio.get", VkApiError.Captcha("img", "sid"), attempt = 1, maxAttempts = 3))
    }

    @Test fun unknown_host_is_retried_even_for_mutations() {
        // DNS never delivered the request — safe to re-send anything.
        assertTrue(VkRetryPolicy.shouldRetry(
            "audio.add", UnknownHostException("api.vk.com"), attempt = 1, maxAttempts = 3))
    }

    @Test fun timeout_retries_reads_but_not_writes() {
        val t = SocketTimeoutException("read timed out")
        assertTrue(VkRetryPolicy.shouldRetry("audio.get", t, attempt = 1, maxAttempts = 3))
        assertFalse(VkRetryPolicy.shouldRetry("audio.add", t, attempt = 1, maxAttempts = 3))
        assertFalse(VkRetryPolicy.shouldRetry("audio.delete", t, attempt = 1, maxAttempts = 3))
    }

    @Test fun io_error_retries_reads_but_not_writes() {
        val io = IOException("connection reset")
        assertTrue(VkRetryPolicy.shouldRetry("audio.get", io, attempt = 2, maxAttempts = 3))
        assertFalse(VkRetryPolicy.shouldRetry("audio.createPlaylist", io, attempt = 1, maxAttempts = 3))
    }

    @Test fun budget_exhausted_stops() {
        assertFalse(VkRetryPolicy.shouldRetry(
            "audio.get", IOException("x"), attempt = 3, maxAttempts = 3))
        assertTrue(VkRetryPolicy.shouldRetry(
            "audio.get", IOException("x"), attempt = 2, maxAttempts = 3))
    }
}
