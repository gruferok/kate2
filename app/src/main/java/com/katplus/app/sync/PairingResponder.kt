package com.katplus.app.sync

import java.util.Locale

/** Outcome of one proof check (docs/lan-sync-protocol.md section 4). */
enum class PairCheck { OK, BAD_CODE, LOCKED, EXPIRED }

/**
 * Responder side of one pairing (docs section 4): owns the code, its
 * generation-time TTL ([SyncProtocol.PAIR_CODE_TTL_MS]) and the
 * [SyncProtocol.MAX_PAIR_ATTEMPTS] lockout. Pure JVM so the burn/expiry rules
 * are unit-testable without sockets — mirrors PairingResponder in
 * desktop/src/Emo.Core/Sync/SyncCrypto.cs and the two must agree rule for rule.
 */
class PairingResponder(
    val myId: String,
    val requesterId: String,
    val requesterNonce: String,
    nowMs: Long,
    val responderNonce: String = SyncCrypto.randomHex(16),
    code: String? = null
) {
    /** 8-char Base32 code; nulled by [burnCode] the moment it is spent. */
    var code: String? = code ?: SyncCrypto.randomPairCode()
        private set

    /** Generation timestamp — the code expires [SyncProtocol.PAIR_CODE_TTL_MS] after it. */
    val issuedAtMs: Long = nowMs

    private var failures = 0

    /** Derived pairing key; kept after OK (it becomes THE key), zeroed by [burnAll]. */
    var key: ByteArray? = null
        private set

    var finished = false
        private set

    fun isExpired(nowMs: Long): Boolean = nowMs - issuedAtMs > SyncProtocol.PAIR_CODE_TTL_MS

    /** Slow (PBKDF2): call off the main thread. Idempotent. */
    fun deriveKey() {
        if (key != null) return
        val c = code ?: return
        key = SyncCrypto.deriveKey(c, requesterId, myId, requesterNonce, responderNonce)
    }

    /**
     * Constant-time proof check. The 3rd wrong proof burns code AND key and
     * returns [PairCheck.LOCKED]; success burns the code immediately (the key
     * survives — it is the pairing key). Expiry burns everything.
     */
    fun check(proof: String, nowMs: Long): PairCheck {
        if (finished || code == null) return PairCheck.BAD_CODE // a spent code is dead
        if (isExpired(nowMs)) {
            burnAll()
            return PairCheck.EXPIRED
        }
        deriveKey()
        val expected = SyncCrypto.confirmProof(key ?: return PairCheck.BAD_CODE, requesterId)
        if (SyncCrypto.constantTimeEquals(expected, proof.lowercase(Locale.ROOT))) {
            finished = true
            burnCode()
            return PairCheck.OK
        }
        return if (++failures >= SyncProtocol.MAX_PAIR_ATTEMPTS) {
            burnAll()
            PairCheck.LOCKED
        } else {
            PairCheck.BAD_CODE
        }
    }

    fun okProof(): String = SyncCrypto.okProof(key!!, myId)

    /** Spends the code (success path): drop it from memory. [key] survives. */
    fun burnCode() {
        code = null
    }

    /** Lockout/expiry path: drop the code and zero the derived key. */
    fun burnAll() {
        code = null
        key?.fill(0)
        key = null
    }
}
