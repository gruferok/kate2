package com.katplus.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Burn/expiry rules of PairingResponder (docs/lan-sync-protocol.md section 4) —
 * the K-26 semantics: TTL 5 minutes from generation, code spent after ONE
 * success, code AND key burned after the 3rd wrong proof. Mirrors the xUnit
 * tests in desktop/tests/Emo.Core.Tests/SyncTests.cs.
 */
class PairingResponderTest {
    private val myId = "fedcba9876543210fedcba9876543210"
    private val requesterId = "0123456789abcdef0123456789abcdef"
    private val nR = "00112233445566778899aabbccddeeff"
    private val nS = "ffeeddccbbaa99887766554433221100"
    private val code = "ABCDEFGH"

    private fun responder(nowMs: Long = 0) =
        PairingResponder(myId, requesterId, nR, nowMs, responderNonce = nS, code = code)

    @Test fun rightCode_ok_burnsCodeKeepsKey() {
        val r = responder()
        val goodProof = SyncCrypto.confirmProof(
            SyncCrypto.deriveKey(code, requesterId, myId, nR, nS), requesterId
        )
        assertEquals(PairCheck.OK, r.check(goodProof, 3_000))
        assertTrue(r.finished)
        assertNull("code must be burned after one success", r.code)
        assertNotNull("the key survives — it becomes the pairing key", r.key)
        assertEquals("41f6a288247f558104f006f2dc3ab0ba856bab4dbfed523d61b53613e9324ab6", r.okProof())
    }

    @Test fun thirdWrongProof_locksAndBurnsCodeAndKey() {
        val r = responder()
        val bad = SyncCrypto.confirmProof(
            SyncCrypto.deriveKey("ZZZZZZZZ", requesterId, myId, nR, nS), requesterId
        )
        assertEquals(PairCheck.BAD_CODE, r.check(bad, 1))
        assertEquals(PairCheck.BAD_CODE, r.check(bad, 2))
        // The 3rd wrong proof burns code AND key in memory (K-26).
        assertEquals(PairCheck.LOCKED, r.check(bad, 3))
        assertNull("code burned", r.code)
        assertNull("derived key zeroed and dropped", r.key)
    }

    @Test fun ttl_fiveMinutesFromGeneration() {
        // At exactly TTL the code is still alive (wrong proof counts an attempt).
        val edge = responder(nowMs = 10_000)
        assertEquals(PairCheck.BAD_CODE, edge.check("deadbeef", 10_000 + SyncProtocol.PAIR_CODE_TTL_MS))
        // One millisecond past it: expired — and burned.
        val over = responder(nowMs = 10_000)
        assertEquals(PairCheck.EXPIRED, over.check("deadbeef", 10_000 + SyncProtocol.PAIR_CODE_TTL_MS + 1))
        assertNull(over.code)
        assertNull(over.key)
    }

    @Test fun generation_isFreshCodeAndNoncePerSession() {
        val a = PairingResponder(myId, requesterId, nR, 0)
        val b = PairingResponder(myId, requesterId, nR, 0)
        // Every session: its own code and its own responder nonce (fresh salt).
        assertTrue(a.code!!.all { ch -> ch in SyncCrypto.PAIR_CODE_ALPHABET })
        assertTrue(b.code!!.all { ch -> ch in SyncCrypto.PAIR_CODE_ALPHABET })
        assertTrue(a.responderNonce != b.responderNonce)
        assertEquals(32, a.responderNonce.length)
    }
}
