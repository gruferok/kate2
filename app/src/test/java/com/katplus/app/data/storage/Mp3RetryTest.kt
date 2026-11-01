package com.katplus.app.data.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K-10: the `.mp3` conversion must not re-try a permanently failing track forever.
 */
class Mp3RetryTest {

    @Test
    fun `a fresh track is attempted`() {
        assertTrue(Mp3Retry.shouldAttempt("-1_1", emptyMap()))
    }

    @Test
    fun `retries are bounded by MAX_ATTEMPTS`() {
        val failures = mapOf("-1_1" to Mp3Retry.MAX_ATTEMPTS - 1)
        assertTrue(Mp3Retry.shouldAttempt("-1_1", failures))
        assertFalse(Mp3Retry.shouldAttempt("-1_1", mapOf("-1_1" to Mp3Retry.MAX_ATTEMPTS)))
        assertFalse(Mp3Retry.shouldAttempt("-1_1", mapOf("-1_1" to Mp3Retry.MAX_ATTEMPTS + 5)))
    }

    @Test
    fun `recordFailures counts each failure once`() {
        val first = Mp3Retry.recordFailures(emptyMap(), listOf("-1_1", "-1_2"))
        assertEquals(mapOf("-1_1" to 1, "-1_2" to 1), first)
        val second = Mp3Retry.recordFailures(first, listOf("-1_1"))
        assertEquals(mapOf("-1_1" to 2, "-1_2" to 1), second)
    }

    @Test
    fun `recordFailures with nothing failed returns the same map`() {
        val before = mapOf("-1_1" to 2)
        assertEquals(before, Mp3Retry.recordFailures(before, emptyList()))
    }

    @Test
    fun `forgetSucceeded drops converted ids`() {
        val before = mapOf("-1_1" to 2, "-1_2" to 1)
        assertEquals(mapOf("-1_2" to 1), Mp3Retry.forgetSucceeded(before, listOf("-1_1")))
    }

    @Test
    fun `pass claims done only when nothing failed or all failures are exhausted`() {
        assertTrue("no failures at all", Mp3Retry.canClaimDone(emptyList(), emptyMap()))
        assertFalse(
            "a failing track with attempts left must be retried",
            Mp3Retry.canClaimDone(listOf("-1_1"), mapOf("-1_1" to 1)),
        )
        assertTrue(
            "every remaining failure has exhausted its attempts",
            Mp3Retry.canClaimDone(
                listOf("-1_1", "-1_2"),
                mapOf("-1_1" to Mp3Retry.MAX_ATTEMPTS, "-1_2" to Mp3Retry.MAX_ATTEMPTS),
            ),
        )
        assertFalse(
            "one exhausted and one not",
            Mp3Retry.canClaimDone(
                listOf("-1_1", "-1_2"),
                mapOf("-1_1" to Mp3Retry.MAX_ATTEMPTS, "-1_2" to 1),
            ),
        )
    }

    @Test
    fun `encode decode round trips`() {
        val failures = mapOf("-1_1" to 1, "local:x/y" to 3, "-2001_10" to 2)
        assertEquals(failures, Mp3Retry.decode(Mp3Retry.encode(failures)))
    }

    @Test
    fun `decode tolerates junk and empty input`() {
        assertTrue(Mp3Retry.decode(null).isEmpty())
        assertTrue(Mp3Retry.decode("").isEmpty())
        assertTrue(Mp3Retry.decode("   ").isEmpty())
        assertEquals(mapOf("-1_1" to 2), Mp3Retry.decode("garbage\n-1_1=2\n=5\nnoequals\n-1_2=x\n"))
    }

    @Test
    fun `an id containing an equals sign survives the round trip`() {
        val failures = mapOf("weird=id" to 2)
        assertEquals(failures, Mp3Retry.decode(Mp3Retry.encode(failures)))
    }

    @Test
    fun `a permanently broken track stops being retried after MAX_ATTEMPTS launches`() {
        // Simulates three launches in which the same single file always fails.
        var failures = emptyMap<String, Int>()
        var claimedDoneAfter = -1
        for (launch in 1..5) {
            val failed = if (Mp3Retry.shouldAttempt("-1_1", failures)) listOf("-1_1") else emptyList()
            failures = Mp3Retry.recordFailures(failures, failed)
            if (claimedDoneAfter < 0 && Mp3Retry.canClaimDone(failed, failures)) claimedDoneAfter = launch
        }
        assertEquals("must stop after MAX_ATTEMPTS launches", Mp3Retry.MAX_ATTEMPTS, claimedDoneAfter)
        assertEquals(Mp3Retry.MAX_ATTEMPTS, failures["-1_1"])
    }
}
