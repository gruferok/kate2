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
}
