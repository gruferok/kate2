package com.katplus.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vectors are the ones in docs/lan-sync-protocol.md section 8 (computed with Python hashlib/hmac). */
class SyncCryptoTest {
    private val requester = "0123456789abcdef0123456789abcdef"
    private val responder = "fedcba9876543210fedcba9876543210"
    private val nR = "00112233445566778899aabbccddeeff"
    private val nS = "ffeeddccbbaa99887766554433221100"
    private val code = "ABCDEFGH"
    private val keyHex = "9e0ce6faaae70587a5bb4333dba4c4e54409bb5545e968eaa210118a5719750b"
    private val sid = "a0a1a2a3a4a5a6a7a8a9aaabacadaeaf" + "b0b1b2b3b4b5b6b7b8b9babbbcbdbebf"

    @Test fun pbkdf2_rfcStyleSanity() {
        val out = SyncCrypto.pbkdf2Sha256("password".toByteArray(), "salt".toByteArray(), 1, 32)
        assertEquals("120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b", out.toHex())
    }

    @Test fun salt_isOrderedByIdButNoncesKeepRoleOrder() {
        assertEquals(
            "EMO-PAIR1|$requester|$responder|$nR|$nS",
            SyncCrypto.pairingSalt(responder, requester, nR, nS)
        )
    }

    @Test fun pairingKey_matchesDocVector() {
        val key = SyncCrypto.deriveKey(code, requester, responder, nR, nS)
        assertEquals(keyHex, key.toHex())
    }

    @Test fun pairCode_kdfVector_codeSaltHexIterations() {
        // The TZ vector: (code, saltHex, iterations=200_000) -> keyHex, raw PBKDF2.
        val out = SyncCrypto.pbkdf2Sha256(
            code.toByteArray(), "00112233445566778899aabbccddeeff".hexToBytes(), 200_000, 32
        )
        assertEquals("207f0c90f1e9e49833a609ae93ba5d41c3d18ca6e625f4bbceb6d32e98fcca9e", out.toHex())
    }

    @Test fun proofs_matchDocVector() {
        val key = keyHex.hexToBytes()
        assertEquals("7d56cb81f72785b5282f510940174561d2f8ff89f59e7826dc9e190385f2cd96", SyncCrypto.confirmProof(key, requester))
        assertEquals("41f6a288247f558104f006f2dc3ab0ba856bab4dbfed523d61b53613e9324ab6", SyncCrypto.okProof(key, responder))
    }

    @Test fun pairFingerprint_matchesDocVector_andIsOrderIndependent() {
        // K-27: the short-auth-string both devices show after pairing.
        val key = keyHex.hexToBytes()
        assertEquals("716679", SyncCrypto.pairFingerprint(key, requester, responder))
        assertEquals("716679", SyncCrypto.pairFingerprint(key, responder, requester))
    }

    @Test fun frameMac_matchesDocVectors() {
        val key = keyHex.hexToBytes()
        assertEquals(
            "92b8ada7958293dc562f9be13d3150cd9fa4915a98096524251fb4b8dcd5f56a",
            SyncCrypto.frameMac(key, sid, requester, 1, 1727270000000, "{\"t\":\"auth\"}")
        )
        assertEquals(
            "0f190191be529f9664fe28127e9c044a76e0c243d08111d5e6799c078cbfa746",
            SyncCrypto.frameMac(key, sid, responder, 7, 1727270001000,
                "{\"t\":\"cmd\",\"id\":\"c1\",\"action\":\"seek\",\"positionMs\":90000}")
        )
    }

    @Test fun pairCode_isEightAlphabetChars() {
        repeat(50) {
            val c = SyncCrypto.randomPairCode()
            assertEquals(SyncCrypto.PAIR_CODE_LENGTH, c.length)
            assertTrue(c.all { ch -> ch in SyncCrypto.PAIR_CODE_ALPHABET })
            // The alphabet excludes 0/1/I/O — the whole point of the encoding.
            assertFalse(c.any { ch -> ch == '0' || ch == '1' || ch == 'I' || ch == 'O' })
        }
    }

    @Test fun pairCode_normalizationAndFormat() {
        // Accepts any case, dashes and spaces; canonical form feeds the KDF.
        assertEquals(code, SyncCrypto.normalizePairCode("abcd-efgh"))
        assertEquals(code, SyncCrypto.normalizePairCode("  abcd efgh "))
        assertEquals(code, SyncCrypto.normalizePairCode("ABCDEFGH"))
        // Rejects 0/1/I/O and wrong lengths — before any KDF work.
        assertNull(SyncCrypto.normalizePairCode("ABCD1FGH"))
        assertNull(SyncCrypto.normalizePairCode("ABCDIFGH"))
        assertNull(SyncCrypto.normalizePairCode("ABCDEFG"))
        assertNull(SyncCrypto.normalizePairCode("ABCDEFGHI"))
        assertNull(SyncCrypto.normalizePairCode("123456"))
        assertEquals("ABCD-EFGH", SyncCrypto.formatPairCode(code))
        assertEquals("ABCD-EFGH", SyncCrypto.formatPairCode(SyncCrypto.normalizePairCode("abcd efgh")!!))
    }
}
