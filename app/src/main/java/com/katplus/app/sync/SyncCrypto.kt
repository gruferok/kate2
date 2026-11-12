package com.katplus.app.sync

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pairing KDF + frame MACs from docs/lan-sync-protocol.md sections 4.1 and 5.
 * Pure JVM so it is unit-tested against the doc's Python-computed vectors.
 */
object SyncCrypto {
    const val PBKDF2_ITERATIONS = 200_000
    const val KEY_BYTES = 32
    private const val PAIR_PREFIX = "EMO-PAIR1"
    private const val FRAME_PREFIX = "EMO1"

    /**
     * Pairing-code alphabet: 32 chars without 0/1/I/O, 8 positions = 40 bits
     * of entropy. Wire/normal form is 8 bare chars; the UI shows XXXX-XXXX.
     */
    const val PAIR_CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    const val PAIR_CODE_LENGTH = 8

    private val random = SecureRandom()

    fun randomHex(bytes: Int = 16): String {
        val b = ByteArray(bytes)
        random.nextBytes(b)
        return b.toHex()
    }

    /** Uniform 8-char code from a CSPRNG over [PAIR_CODE_ALPHABET] (no modulo bias). */
    fun randomPairCode(): String = buildString(PAIR_CODE_LENGTH) {
        repeat(PAIR_CODE_LENGTH) { append(PAIR_CODE_ALPHABET[random.nextInt(PAIR_CODE_ALPHABET.length)]) }
    }

    /** UI form of a code: "XXXXXXXX" -> "XXXX-XXXX". */
    fun formatPairCode(code: String): String =
        if (code.length == PAIR_CODE_LENGTH) code.substring(0, 4) + "-" + code.substring(4) else code

    /**
     * Canonical form of user input: trims, drops '-' and spaces, uppercases
     * (Locale.ROOT). Returns null unless the result is exactly [PAIR_CODE_LENGTH]
     * chars of [PAIR_CODE_ALPHABET] — so 0/1/I/O and wrong lengths are rejected
     * before any KDF work. The derived key must be fed THIS form.
     */
    fun normalizePairCode(input: String): String? {
        val s = input.trim().replace("-", "").replace(" ", "").uppercase(Locale.ROOT)
        return s.takeIf { it.length == PAIR_CODE_LENGTH && it.all { ch -> ch in PAIR_CODE_ALPHABET } }
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /**
     * Hand-rolled PBKDF2 (RFC 8018) instead of SecretKeyFactory
     * "PBKDF2WithHmacSHA256": that algorithm only exists on Android API 26+,
     * and minSdk is 24.
     */
    fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        // An empty key is rejected by SecretKeySpec; pairing codes are never
        // empty but keep the primitive total.
        mac.init(SecretKeySpec(if (password.isEmpty()) ByteArray(1) else password, "HmacSHA256"))
        val hLen = 32
        val blocks = (dkLen + hLen - 1) / hLen
        val out = ByteArray(dkLen)
        var offset = 0
        for (i in 1..blocks) {
            mac.update(salt)
            mac.update(byteArrayOf((i ushr 24).toByte(), (i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte()))
            var u = mac.doFinal()
            val t = u.copyOf()
            for (c in 2..iterations) {
                u = mac.doFinal(u)
                for (k in t.indices) t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
            }
            val n = minOf(hLen, dkLen - offset)
            System.arraycopy(t, 0, out, offset, n)
            offset += n
        }
        return out
    }

    fun pairingSalt(idA: String, idB: String, requesterNonce: String, responderNonce: String): String {
        val lo = if (idA <= idB) idA else idB
        val hi = if (idA <= idB) idB else idA
        return "$PAIR_PREFIX|$lo|$hi|$requesterNonce|$responderNonce"
    }

    fun deriveKey(
        pin: String,
        requesterId: String,
        responderId: String,
        requesterNonce: String,
        responderNonce: String,
        iterations: Int = PBKDF2_ITERATIONS
    ): ByteArray = pbkdf2Sha256(
        pin.toByteArray(Charsets.UTF_8),
        pairingSalt(requesterId, responderId, requesterNonce, responderNonce).toByteArray(Charsets.UTF_8),
        iterations,
        KEY_BYTES
    )

    fun confirmProof(key: ByteArray, requesterId: String): String =
        hmacSha256(key, "$PAIR_PREFIX|confirm|$requesterId".toByteArray(Charsets.UTF_8)).toHex()

    fun okProof(key: ByteArray, responderId: String): String =
        hmacSha256(key, "$PAIR_PREFIX|ok|$responderId".toByteArray(Charsets.UTF_8)).toHex()

    /**
     * K-27: short-auth-string fingerprint of a freshly established pairing
     * key. Both devices display the same six digits; a spoofed beacon that
     * redirected one side to an impostor yields a DIFFERENT key there, so the
     * digits won't match and the user aborts. Device ids are canonicalised
     * (sorted) so requester and responder derive the identical value.
     */
    fun pairFingerprint(key: ByteArray, idA: String, idB: String): String {
        val (a, b) = if (idA <= idB) idA to idB else idB to idA
        val mac = hmacSha256(key, "$PAIR_PREFIX|fp|$a|$b".toByteArray(Charsets.UTF_8))
        val n = (((mac[0].toInt() and 0xff) shl 16) or
            ((mac[1].toInt() and 0xff) shl 8) or
            (mac[2].toInt() and 0xff)) % 1_000_000
        return n.toString().padStart(6, '0')
    }

    fun canonical(sid: String, senderId: String, seq: Long, ts: Long, p: String): String =
        "$FRAME_PREFIX|$sid|$senderId|$seq|$ts|$p"

    fun frameMac(key: ByteArray, sid: String, senderId: String, seq: Long, ts: Long, p: String): String =
        hmacSha256(key, canonical(sid, senderId, seq, ts, p).toByteArray(Charsets.UTF_8)).toHex()

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))
}

fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xff
        sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0x0f])
    }
    return sb.toString()
}

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "odd hex length" }
    return ByteArray(length / 2) { i -> substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}

/**
 * One direction pair of a ready connection: signs outgoing frames with an
 * increasing seq and verifies incoming ones (MAC, then strict seq increase,
 * then timestamp window). Not thread-safe by itself — callers serialise.
 */
class SecureChannel(
    private val key: ByteArray,
    private val sid: String,
    private val myId: String,
    private val peerId: String
) {
    private var sendSeq = 0L
    var lastRecvSeq = 0L
        private set

    sealed class Verify {
        data class Ok(val payload: String, val ts: Long) : Verify()
        /** Frame is authentic but outside the ts window: drop it, keep the connection. */
        data class Stale(val ts: Long) : Verify()
        data class Fatal(val code: String) : Verify()
    }

    @Synchronized
    fun sign(payload: String, ts: Long): SignedFrame {
        val seq = ++sendSeq
        return SignedFrame(seq, ts, payload, SyncCrypto.frameMac(key, sid, myId, seq, ts, payload))
    }

    /** [localNowCorrected] = local clock + current offset estimate (peer clock domain). */
    @Synchronized
    fun verify(frame: SignedFrame, localNowCorrected: Long): Verify {
        val expected = SyncCrypto.frameMac(key, sid, peerId, frame.seq, frame.ts, frame.p)
        if (!SyncCrypto.constantTimeEquals(expected, frame.mac.lowercase())) return Verify.Fatal(ErrorCodes.BAD_MAC)
        if (frame.seq <= lastRecvSeq) return Verify.Fatal(ErrorCodes.REPLAY)
        lastRecvSeq = frame.seq
        if (kotlin.math.abs(frame.ts - localNowCorrected) > SyncProtocol.TS_WINDOW_MS) return Verify.Stale(frame.ts)
        return Verify.Ok(frame.p, frame.ts)
    }

    companion object {
        fun parseFrame(obj: com.google.gson.JsonObject): SignedFrame? = try {
            val seq = obj.get("seq")?.asLong
            val ts = obj.get("ts")?.asLong
            val p = obj.get("p")?.asString
            val mac = obj.get("mac")?.asString
            if (seq == null || ts == null || p == null || mac == null) null else SignedFrame(seq, ts, p, mac)
        } catch (_: Exception) {
            null
        }
    }
}
