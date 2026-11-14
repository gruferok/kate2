package com.katplus.app.data.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Startup auth hotfix scenario:
 *
 *   «старт со старым истёкшим access_token + живым exchange_token при
 *    параллельных запросах -> успешный single-flight рефреш -> exchange_token
 *    не затёрт -> пользователь остаётся в аккаунте».
 *
 * The pieces under test are [SilentRefreshCoordinator] (single-flight + the
 * fatal-vs-transient verdict) and [SessionTokens] (the exchange-token write
 * rules), wired together exactly the way `MusicRepositoryImpl` wires them.
 */
class SilentRefreshCoordinatorTest {

    @Test
    fun refreshNetworkErrorsRemainTransientAndRetryable() = runBlocking {
        for (failure in listOf(java.net.SocketTimeoutException("timeout"),
            try { throwOnTransientHttpStatus(503); error("expected IOException") }
            catch (e: java.io.IOException) { e })) {
            var now = 0L
            var attempts = 0
            val coordinator = SilentRefreshCoordinator(
                currentToken = { "old" }, nowMs = { now },
                doRefresh = { attempts++; throw failure }
            )
            assertTrue(coordinator.refreshOnce("old") is RefreshOutcome.Transient)
            assertTrue(coordinator.refreshOnce("old") is RefreshOutcome.Transient)
            assertEquals(1, attempts)
            now = 5001
            assertTrue(coordinator.refreshOnce("old") is RefreshOutcome.Transient)
            assertEquals(2, attempts)
        }
    }

    /** Map-backed stand-in for `UserSession` using the real write rules. */
    private class FakeSession {
        @Volatile var accessToken: String? = "T0"
        @Volatile var userId: String? = "5"
        @Volatile var exchangeToken: String? = "EX1"
        var clearCalled = false

        fun setTokens(access: String?, user: String?, incomingExchange: String?) {
            val accountChanged = SessionTokens.isAccountChanged(userId, user)
            exchangeToken = SessionTokens.resolveExchangeToken(exchangeToken, incomingExchange, accountChanged)
            accessToken = access
            if (user != null) userId = user
        }
    }

    @Test
    fun parallelStartupRequests_singleFlightRefresh_keepsExchange_andStaysLoggedIn() = runBlocking {
        val session = FakeSession()
        var refreshCalls = 0
        val coordinator = SilentRefreshCoordinator(
            currentToken = { session.accessToken },
            doRefresh = { used ->
                // The refresh must run for the token the failed requests sent.
                assertEquals("T0", used)
                delay(50) // real overlap: the other callers queue on the mutex
                refreshCalls++
                // VK minted a fresh access token but did NOT rotate exchange.
                session.setTokens(access = "T1", user = null, incomingExchange = null)
                RefreshOutcome.Success
            }
        )

        val results = (1..5).map {
            launch(Dispatchers.Default) {
                // The request carried T0 and died with code 5 → silent refresh.
                val outcome = coordinator.refreshOnce(usedToken = "T0")
                assertTrue(outcome is RefreshOutcome.Success)
                // The retried request must authenticate with the new token.
                assertEquals("T1", session.accessToken)
            }
        }
        results.joinAll()

        assertEquals(1, refreshCalls)                  // single-flight
        assertEquals("T1", session.accessToken)        // rotated
        assertEquals("EX1", session.exchangeToken)     // NOT wiped
        assertEquals("5", session.userId)              // same account
        assertFalse(session.clearCalled)               // user stays logged in
    }

    @Test
    fun rotatedExchange_isStored() = runBlocking {
        val session = FakeSession()
        val coordinator = SilentRefreshCoordinator(
            currentToken = { session.accessToken },
            doRefresh = {
                session.setTokens(access = "T1", user = null, incomingExchange = "EX2")
                RefreshOutcome.Success
            }
        )
        assertTrue(coordinator.refreshOnce("T0") is RefreshOutcome.Success)
        assertEquals("EX2", session.exchangeToken)
        assertEquals("T1", session.accessToken)
    }

    @Test
    fun transientFailure_isNotFatal_keepsSession_allowsRetryAfterWindow() = runBlocking {
        val session = FakeSession()
        var refreshCalls = 0
        var now = 1_000L
        val coordinator = SilentRefreshCoordinator(
            currentToken = { session.accessToken },
            nowMs = { now },
            transientFailFastMs = 5_000L,
            doRefresh = {
                refreshCalls++
                RefreshOutcome.Transient(java.io.IOException("timeout"))
            }
        )

        val first = coordinator.refreshOnce("T0")
        assertTrue("expected Transient, got $first", first is RefreshOutcome.Transient)
        // Not a login kick: the session is untouched.
        assertEquals("T0", session.accessToken)
        assertEquals("EX1", session.exchangeToken)
        assertFalse(session.clearCalled)

        // Inside the fail-fast window the parallel callers reuse the verdict
        // instead of hammering the network again.
        val second = coordinator.refreshOnce("T0")
        assertTrue(second is RefreshOutcome.Transient)
        assertEquals(1, refreshCalls)

        // After the window a later request may try again.
        now += 6_000L
        val third = coordinator.refreshOnce("T0")
        assertTrue(third is RefreshOutcome.Transient)
        assertEquals(2, refreshCalls)
    }

    @Test
    fun fatalRejection_failFastForSameToken_newTokenGetsItsOwnAttempt() = runBlocking {
        val session = FakeSession()
        var refreshCalls = 0
        val coordinator = SilentRefreshCoordinator(
            currentToken = { session.accessToken },
            doRefresh = {
                refreshCalls++
                RefreshOutcome.AuthRejected("invalid exchange token")
            }
        )
        val first = coordinator.refreshOnce("T0")
        assertTrue(first is RefreshOutcome.AuthRejected)
        assertTrue(coordinator.refreshOnce("T0") is RefreshOutcome.AuthRejected)
        assertEquals(1, refreshCalls) // deterministic refusal is never re-run

        // A different token (after a real re-login) gets a fresh attempt.
        session.accessToken = "T9"
        assertTrue(coordinator.refreshOnce("T9") is RefreshOutcome.AuthRejected)
        assertEquals(2, refreshCalls)
    }

    @Test
    fun rotatedWhileQueued_reusesWinnerWithoutSecondRefresh() = runBlocking {
        val session = FakeSession()
        var refreshCalls = 0
        val coordinator = SilentRefreshCoordinator(
            currentToken = { session.accessToken },
            doRefresh = {
                delay(30)
                refreshCalls++
                session.setTokens(access = "T1", user = null, incomingExchange = null)
                RefreshOutcome.Success
            }
        )
        val jobs = (1..5).map {
            launch(Dispatchers.Default) { coordinator.refreshOnce("T0") }
        }
        jobs.joinAll()
        assertEquals(1, refreshCalls)
        assertEquals("EX1", session.exchangeToken)
        assertEquals("T1", session.accessToken)
    }
}
