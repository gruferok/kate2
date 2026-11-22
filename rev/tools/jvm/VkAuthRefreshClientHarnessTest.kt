package com.katplus.app.data.session

import android.content.Context
import com.katplus.app.data.log.AppLogger
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real VkAuthRefreshClient with in-memory Android and OkHttp test doubles. */
class VkAuthRefreshClientHarnessTest {
    private fun runFailure(target: String, failure: Boolean) = runBlocking {
        val context = Context()
        val prefs = context.getSharedPreferences("vk_auth_cache", Context.MODE_PRIVATE)
        if (target == "auth.refreshToken") {
            prefs.edit().putString("vk_gcm_receipt", "receipt")
                .putLong("vk_gcm_receipt_created_at", System.currentTimeMillis()).apply()
        }
        val session = UserSession(exchange = if (target == "auth.refreshTokens") "exchange" else null)
        val calls = mutableListOf<String>()
        val http = OkHttpClient { req ->
            val endpoint = req.url.substringAfterLast('/')
            calls.add(endpoint)
            if (endpoint == target) {
                if (failure) throw SocketTimeoutException("timeout")
                Response(503, ResponseBody("{\"error\":{\"error_code\":5}}".toByteArray()))
            } else if (endpoint == "checkin") {
                // Protobuf fields 7 and 8, both fixed64.
                Response(200, ResponseBody(byteArrayOf(0x39, 1, 0, 0, 0, 0, 0, 0, 0, 0x41, 2, 0, 0, 0, 0, 0, 0, 0)))
            } else error("unexpected endpoint $endpoint")
        }
        val client = VkAuthRefreshClient(context, http, session, AppLogger(), VkDeviceIdProvider(), VkUserAgentProvider())
        val result = client.refresh("old")
        assertEquals(target, calls.last())
        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(classifyRefreshFailures(listOf(result.exceptionOrNull())) is RefreshOutcome.Transient)
        assertEquals("old", session.getToken())
        if (target == "auth.refreshTokens") assertEquals("exchange", session.getExchangeToken())
    }

    @Test fun timeoutsAreTransientAtEveryEndpoint() {
        for (target in listOf("auth.refreshTokens", "auth.refreshToken", "checkin", "register3")) runFailure(target, true)
    }
    @Test fun serverErrorsAreTransientAtEveryEndpoint() {
        for (target in listOf("auth.refreshTokens", "auth.refreshToken", "checkin", "register3")) runFailure(target, false)
    }

    // ── F-A5: parseCheckinResponse vs garbage protobuf ──────────────────────
    // Before the guard, a huge length-delimited len varint cast to Int went
    // NEGATIVE and moved pos BACKWARD — an infinite loop over the same bytes.

    private fun parserClient() = VkAuthRefreshClient(
        Context(), OkHttpClient { error("no HTTP expected") }, UserSession(exchange = null),
        AppLogger(), VkDeviceIdProvider(), VkUserAgentProvider()
    )

    /** field1/wire2 + len = 0xFFFFFFFFFFFFFFF0 (toInt() = −16 → old code looped). */
    @Test fun garbageLenVarintReturnsNullInsteadOfLooping() {
        val data = byteArrayOf(
            0x0A,
            0xF0.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x01
        )
        assertNull(parserClient().parseCheckinResponse(data))
    }

    /** Positive-but-oversized len (2^31 + 1) must not wrap the Int offset. */
    @Test fun oversizedLenReturnsNull() {
        val data = byteArrayOf(
            0x0A,
            0x81.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x08,
            0x01, 0x02
        )
        assertNull(parserClient().parseCheckinResponse(data))
    }

    /** Declared length longer than the remaining bytes. */
    @Test fun truncatedLengthDelimitedReturnsNull() {
        assertNull(parserClient().parseCheckinResponse(byteArrayOf(0x0A, 0x05, 0x01)))
    }

    /** fixed32 tag with fewer than 4 bytes left. */
    @Test fun truncatedFixed32ReturnsNull() {
        assertNull(parserClient().parseCheckinResponse(byteArrayOf(0x0D, 0x01, 0x02)))
    }

    /** Regression: the real check-in payload (fields 7 and 8, fixed64) still parses. */
    @Test fun validFixed64PairStillParses() {
        val data = byteArrayOf(0x39, 1, 0, 0, 0, 0, 0, 0, 0, 0x41, 2, 0, 0, 0, 0, 0, 0, 0)
        val auth = parserClient().parseCheckinResponse(data)
        assertNotNull(auth)
        assertEquals("1", auth!!.aid)
        assertEquals("2", auth.securityToken)
    }

    /** A sweep of deterministic garbage must always terminate (null or a parse). */
    @Test fun randomGarbageAlwaysTerminates() {
        val rnd = java.util.Random(42)
        val client = parserClient()
        repeat(300) {
            val data = ByteArray(rnd.nextInt(64)) { rnd.nextInt(256).toByte() }
            client.parseCheckinResponse(data) // must not hang or throw
        }
    }
}
