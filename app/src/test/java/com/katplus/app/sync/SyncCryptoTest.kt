package com.katplus.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vectors are the ones in docs/lan-sync-protocol.md section 8 (computed with Python hashlib/hmac). */
class SyncCryptoTest {
    private val requester = "0123456789abcdef0123456789abcdef"
    private val responder = "fedcba9876543210fedcba9876543210"
    private val nR = "00112233445566778899aabbccddeeff"
    private val nS = "ffeeddccbbaa99887766554433221100"
    private val keyHex = "12fdffe69d1f3019dd55db069923a2e87c055681b98f30dc042b8a38efe61c5b"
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
        val key = SyncCrypto.deriveKey("123456", requester, responder, nR, nS)
        assertEquals(keyHex, key.toHex())
    }

    @Test fun proofs_matchDocVector() {
        val key = keyHex.hexToBytes()
        assertEquals("86a67ad0706fd7b7cd33c30202be085d58f60c0bbe7c5d438a17dd3b16290a37", SyncCrypto.confirmProof(key, requester))
        assertEquals("a8af1a9570eee579050046d24898f399a395f736a18921374de5af62c4b647bd", SyncCrypto.okProof(key, responder))
    }

    @Test fun frameMac_matchesDocVectors() {
        val key = keyHex.hexToBytes()
        assertEquals(
            "5ae836578a7a993a9d6bf41aa40ae27f3b2d47757c50dc382146a5b0522db246",
            SyncCrypto.frameMac(key, sid, requester, 1, 1727270000000, "{\"t\":\"auth\"}")
        )
        assertEquals(
            "c3d066a6116065321b571fb59ee109620031152983409f9788200a28abee6aa5",
            SyncCrypto.frameMac(key, sid, responder, 7, 1727270001000,
                "{\"t\":\"cmd\",\"id\":\"c1\",\"action\":\"seek\",\"positionMs\":90000}")
        )
    }

    @Test fun pin_isSixDigits() {
        repeat(50) { assertTrue(SyncCrypto.randomPin().matches(Regex("^\\d{6}$"))) }
    }
}
