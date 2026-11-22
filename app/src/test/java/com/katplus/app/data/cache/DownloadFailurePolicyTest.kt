package com.katplus.app.data.cache

import com.katplus.app.data.cache.DownloadFailurePolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * K-35: a pause/stop must never burn a retry attempt; everything else keeps
 * the historical verdicts (permanent fails, network re-queues, backoff burns).
 */
class DownloadFailurePolicyTest {

    private fun classify(
        stopping: Boolean = false,
        trackUnavailable: Boolean = false,
        httpCode: Int? = null,
        online: Boolean = true,
        networkException: Boolean = false
    ) = DownloadFailurePolicy.classify(stopping, trackUnavailable, httpCode, online, networkException)

    /** THE regression: pause-abort in the race window — attempt kept. */
    @Test fun stoppingWinsOverEverything() {
        assertEquals(Action.REQUEUE_IMMEDIATE, classify(stopping = true))
        assertEquals(Action.REQUEUE_IMMEDIATE, classify(stopping = true, trackUnavailable = true))
        assertEquals(Action.REQUEUE_IMMEDIATE, classify(stopping = true, httpCode = 404))
        assertEquals(Action.REQUEUE_IMMEDIATE, classify(stopping = true, online = false))
        assertEquals(Action.REQUEUE_IMMEDIATE, classify(stopping = true, networkException = true))
    }

    @Test fun trackUnavailableIsPermanent() {
        assertEquals(Action.FAIL_PERMANENT, classify(trackUnavailable = true))
    }

    @Test fun http4xxIsPermanent() {
        assertEquals(Action.FAIL_PERMANENT, classify(httpCode = 404))
        assertEquals(Action.FAIL_PERMANENT, classify(httpCode = 403))
        assertEquals(Action.FAIL_PERMANENT, classify(httpCode = 499))
    }

    @Test fun http5xxBurnsAnAttempt() {
        assertEquals(Action.BURN_ATTEMPT, classify(httpCode = 503))
    }

    @Test fun offlineKeepsAttempt() {
        assertEquals(Action.REQUEUE_LATER, classify(online = false))
    }

    @Test fun networkExceptionKeepsAttempt() {
        assertEquals(Action.REQUEUE_LATER, classify(networkException = true))
    }

    @Test fun genuineFailureBurnsAnAttempt() {
        assertEquals(Action.BURN_ATTEMPT, classify())
    }
}
