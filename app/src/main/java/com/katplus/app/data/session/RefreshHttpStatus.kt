package com.katplus.app.data.session

import java.io.IOException

/** A server outage cannot prove that a VK session has been rejected. */
internal fun throwOnTransientHttpStatus(status: Int) {
    if (status in 500..599 || status == 408 || status == 429) {
        throw IOException("Refresh endpoint temporarily unavailable (HTTP $status)")
    }
}

/** Retain transport failures even if a later fallback returned a rejection. */
internal fun classifyRefreshFailures(errors: List<Throwable?>): RefreshOutcome {
    val network = errors.firstOrNull { error ->
        error != null && generateSequence(error) { it.cause }.any {
            it is IOException || it is InterruptedException
        }
    }
    return if (network != null) RefreshOutcome.Transient(network)
    else RefreshOutcome.AuthRejected(errors.filterNotNull().firstOrNull()?.message ?: "no refresh path produced a token")
}
