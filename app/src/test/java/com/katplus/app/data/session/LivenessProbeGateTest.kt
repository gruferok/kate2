package com.katplus.app.data.session

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LivenessProbeGateTest {
    @Test
    fun concurrent_calls_for_same_dead_token_probe_only_once() = runBlocking {
        var probes = 0
        var sessionToken: String? = "dead_tok"
        val gate = LivenessProbeGate(
            currentToken = { sessionToken },
            probeDead = {
                probes++
                delay(20)
                true
            }
        )

        val verdicts = (1..5).map { async { gate.isTokenReallyDead("dead_tok") } }.awaitAll()
        assertTrue(verdicts.all { it })
        assertEquals(1, probes)

        gate.reset()
        sessionToken = "alive_tok"
        assertFalse(gate.isTokenReallyDead("dead_tok"))
    }

    @Test
    fun probe_exception_keeps_session() = runBlocking {
        val gate = LivenessProbeGate(
            currentToken = { "tok" },
            probeDead = { throw java.io.IOException("timeout") }
        )
        assertFalse(gate.isTokenReallyDead("tok"))
    }
}
