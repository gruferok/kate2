package com.katplus.app.data.cache

/**
 * K-35: pure decision rules for a failed download attempt.
 *
 * The previous code decided inside [DownloadManager.handleFailure] only by the
 * exception shape, so a user-requested pause — which aborts in-flight transfers
 * with ordinary exceptions ("Canceled", "stream closed") BEFORE the worker sees
 * its CancellationException — fell through to the burn path: one retry attempt
 * was consumed and an exponential backoff delayed the resume by minutes. The
 * `stopping` verdict now wins over everything else.
 */
object DownloadFailurePolicy {

    enum class Action {
        /** Our own pause/stop aborted the transfer: re-queue, KEEP the attempt, no backoff. */
        REQUEUE_IMMEDIATE,

        /** Permanent condition (no playable URL, HTTP 4xx): FAILED, no auto-retry. */
        FAIL_PERMANENT,

        /** Offline or a network-flap exception: re-queue, KEEP the attempt, short delay. */
        REQUEUE_LATER,

        /** Genuine failure: burn one retry attempt with exponential backoff. */
        BURN_ATTEMPT
    }

    /**
     * @param stopping the manager is pausing/restarting its worker pool right now.
     * @param trackUnavailable VK returned no playable URL (removed / region-blocked).
     * @param httpCode the HTTP status the server actually returned, if any.
     * @param online device network state at the moment of the failure.
     * @param networkException the exception matches a transport-outage pattern.
     */
    fun classify(
        stopping: Boolean,
        trackUnavailable: Boolean,
        httpCode: Int?,
        online: Boolean,
        networkException: Boolean
    ): Action = when {
        // Pause/stop wins over every other verdict: the row did not fail on its
        // own, so it must not lose an attempt or wait out a backoff window.
        stopping -> Action.REQUEUE_IMMEDIATE
        trackUnavailable -> Action.FAIL_PERMANENT
        httpCode != null && httpCode in 400..499 -> Action.FAIL_PERMANENT
        !online || networkException -> Action.REQUEUE_LATER
        else -> Action.BURN_ATTEMPT
    }
}
