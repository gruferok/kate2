package com.katplus.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecureChannelTest {
    private val key = "12fdffe69d1f3019dd55db069923a2e87c055681b98f30dc042b8a38efe61c5b".hexToBytes()
    private val a = "0123456789abcdef0123456789abcdef"
    private val b = "fedcba9876543210fedcba9876543210"
    private val sid = "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
    private val now = 1727270000000L

    private fun pair() = SecureChannel(key, sid, a, b) to SecureChannel(key, sid, b, a)

    @Test fun signedFrame_verifiesOnPeer_andSeqIncreases() {
        val (ca, cb) = pair()
        val f1 = ca.sign("{\"t\":\"auth\"}", now)
        val f2 = ca.sign("{\"t\":\"ping\",\"t0\":1}", now + 5)
        assertEquals(1L, f1.seq)
        assertEquals(2L, f2.seq)
        assertTrue(cb.verify(f1, now) is SecureChannel.Verify.Ok)
        assertTrue(cb.verify(f2, now) is SecureChannel.Verify.Ok)
    }

    @Test fun replayedFrame_isRejected() {
        val (ca, cb) = pair()
        val f1 = ca.sign("{\"t\":\"auth\"}", now)
        assertTrue(cb.verify(f1, now) is SecureChannel.Verify.Ok)
        val again = cb.verify(f1, now)
        assertEquals(SecureChannel.Verify.Fatal(ErrorCodes.REPLAY), again)
    }

    @Test fun reorderedOlderFrame_isRejected() {
        val (ca, cb) = pair()
        val f1 = ca.sign("{\"t\":\"a\"}", now)
        val f2 = ca.sign("{\"t\":\"b\"}", now)
        assertTrue(cb.verify(f2, now) is SecureChannel.Verify.Ok)
        assertEquals(SecureChannel.Verify.Fatal(ErrorCodes.REPLAY), cb.verify(f1, now))
    }

    @Test fun tamperedPayload_failsMac() {
        val (ca, cb) = pair()
        val f = ca.sign("{\"t\":\"cmd\",\"action\":\"pause\"}", now)
        val bad = f.copy(p = "{\"t\":\"cmd\",\"action\":\"next\"}")
        assertEquals(SecureChannel.Verify.Fatal(ErrorCodes.BAD_MAC), cb.verify(bad, now))
    }

    @Test fun frameFromOtherSession_failsMac() {
        val other = SecureChannel(key, sid.reversed(), a, b)
        val (_, cb) = pair()
        val f = other.sign("{\"t\":\"auth\"}", now)
        assertEquals(SecureChannel.Verify.Fatal(ErrorCodes.BAD_MAC), cb.verify(f, now))
    }

    @Test fun reflectedOwnFrame_failsMac() {
        val (ca, _) = pair()
        val f = ca.sign("{\"t\":\"auth\"}", now)
        // Sender id is part of the MAC input, so bouncing A's frame back to A fails.
        assertEquals(SecureChannel.Verify.Fatal(ErrorCodes.BAD_MAC), ca.verify(f, now))
    }

    @Test fun staleTimestamp_isDroppedNotFatal() {
        val (ca, cb) = pair()
        val f = ca.sign("{\"t\":\"state\"}", now - 10 * 60_000L)
        assertTrue(cb.verify(f, now) is SecureChannel.Verify.Stale)
    }
}
