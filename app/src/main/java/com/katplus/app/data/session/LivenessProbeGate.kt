package com.katplus.app.data.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Single-flight gate around the base-method (`users.get`) liveness probe.
 *
 * When multiple concurrent requests hit `error_code = 5` and refresh fails with
 * [RefreshOutcome.AuthRejected], only one liveness probe runs for that token;
 * concurrent callers reuse its verdict instead of flooding `users.get`.
 */
class LivenessProbeGate(
    private val currentToken: () -> String?,
    private val probeDead: suspend (token: String) -> Boolean
) {
    private val mutex = Mutex()
    private var confirmedDeadToken: String? = null

    suspend fun isTokenReallyDead(usedToken: String): Boolean = mutex.withLock {
        val current = currentToken()?.trim()
        if (!current.isNullOrEmpty() && usedToken.isNotBlank() && current != usedToken) {
            // Session already moved on to another token while we waited.
            return false
        }
        val target = if (usedToken.isNotBlank()) usedToken else current.orEmpty()
        if (target.isEmpty()) return false
        if (target == confirmedDeadToken) return true

        val dead = try {
            probeDead(target)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

        if (dead && currentToken()?.trim().let { it.isNullOrEmpty() || it == target }) {
            confirmedDeadToken = target
            return true
        }
        false
    }

    suspend fun reset() {
        mutex.withLock {
            confirmedDeadToken = null
        }
    }
}
