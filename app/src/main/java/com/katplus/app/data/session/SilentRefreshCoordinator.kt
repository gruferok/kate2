package com.katplus.app.data.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Outcome of one silent token refresh. Split so callers can tell
 * "the session is dead, the user must log in again" apart from
 * "the network hiccuped mid-refresh" — only the former may kick the user to
 * the login screen (the hotfix requirement).
 */
sealed class RefreshOutcome {
    /** A fresh access token is installed in the session. */
    object Success : RefreshOutcome()

    /** VK (or the refresh window rules) said no: re-auth is the only way on. */
    data class AuthRejected(val reason: String) : RefreshOutcome()

    /**
     * Timeout / DNS / IO — the refresh may work on the next attempt. The
     * session must be kept as-is and the UI must NOT be sent to login.
     */
    data class Transient(val cause: Throwable) : RefreshOutcome()
}

/**
 * Single-flight guard around the silent token refresh.
 *
 * When 3–5 parallel requests all hit `error_code == 5` on the same stale
 * access token at cold start, exactly ONE refresh round may run: every extra
 * `auth.refreshTokens` rotates the exchange token again for nothing (and the
 * FCM path would feed VK an already-replaced token). The rest wait on the
 * mutex and then succeed instantly because the session token has moved on.
 *
 * A failed attempt is remembered for its token:
 *  - [RefreshOutcome.AuthRejected] is deterministic — the same dead token is
 *    never re-refreshed (fail-fast), same as the desktop `_lastFailedToken`;
 *  - [RefreshOutcome.Transient] gets a short fail-fast window
 *    ([transientFailFastMs]) so a burst of parallel failures doesn't hammer
 *    the network in turn, but a later request may still retry.
 *
 * Pure Kotlin (injectable clock and refresh body) — unit-testable on the JVM.
 */
class SilentRefreshCoordinator(
    private val currentToken: () -> String?,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val transientFailFastMs: Long = 5_000L,
    private val doRefresh: suspend (usedToken: String) -> RefreshOutcome
) {
    private val mutex = Mutex()

    private var failedToken: String? = null
    private var failure: RefreshOutcome? = null
    private var failureAtMs: Long = 0L

    /**
     * Refresh the session after [usedToken] (the token the FAILED request
     * actually carried) died with `error_code == 5`. Serialised: concurrent
     * callers either wait for the winner and reuse its token, or see the
     * recorded verdict for this token without re-running the refresh.
     */
    suspend fun refreshOnce(usedToken: String): RefreshOutcome = mutex.withLock {
        // A concurrent refresh already rotated the token while we queued:
        // reuse it — no network, no second rotation of the exchange token.
        val current = currentToken()
        if (!current.isNullOrBlank() && current != usedToken) {
            return RefreshOutcome.Success
        }
        // Recorded verdict for this very token.
        if (usedToken.isNotBlank() && usedToken == failedToken) {
            val f = failure
            if (f is RefreshOutcome.AuthRejected) return f
            if (f is RefreshOutcome.Transient && nowMs() - failureAtMs < transientFailFastMs) return f
        }

        val outcome = try {
            doRefresh(usedToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The refresh body itself fell over on transport — same verdict as
            // a Transient outcome; NEVER a login kick.
            RefreshOutcome.Transient(e)
        }

        when (outcome) {
            is RefreshOutcome.Success -> {
                failedToken = null
                failure = null
            }
            else -> {
                failedToken = usedToken
                failure = outcome
                failureAtMs = nowMs()
            }
        }
        outcome
    }

    suspend fun reset() = mutex.withLock {
        failedToken = null
        failure = null
        failureAtMs = 0L
    }
}
