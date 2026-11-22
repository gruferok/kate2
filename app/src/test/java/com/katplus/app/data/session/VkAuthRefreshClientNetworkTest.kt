package com.katplus.app.data.session

import android.content.Context
import android.content.SharedPreferences
import com.katplus.app.data.log.AppLogger
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock

/** Exercises the real client, including its internal exception handlers. */
class VkAuthRefreshClientNetworkTest {
    private fun client(exchange: String?, receipt: String?, status: Int?, failure: IOException?, cachedCheckin: Boolean = false): VkAuthRefreshClient {
        val context = mock(Context::class.java)
        val prefs = mock(SharedPreferences::class.java)
        val session = mock(UserSession::class.java)
        val device = mock(VkDeviceIdProvider::class.java)
        val agent = mock(VkUserAgentProvider::class.java)
        `when`(context.getSharedPreferences("vk_auth_cache", Context.MODE_PRIVATE)).thenReturn(prefs)
        `when`(session.getToken()).thenReturn("old")
        `when`(session.getExchangeToken()).thenReturn(exchange)
        `when`(device.get()).thenReturn("device")
        `when`(agent.userAgent()).thenReturn("test")
        `when`(prefs.getString("vk_gcm_receipt", null)).thenReturn(receipt)
        `when`(prefs.getLong("vk_gcm_receipt_created_at", 0L)).thenReturn(System.currentTimeMillis())
        if (cachedCheckin) {
            `when`(prefs.getString("google_aid", null)).thenReturn("aid")
            `when`(prefs.getString("google_security_token", null)).thenReturn("security")
        }
        val editor = mock(SharedPreferences.Editor::class.java)
        `when`(prefs.edit()).thenReturn(editor)
        `when`(editor.remove(org.mockito.ArgumentMatchers.anyString())).thenReturn(editor)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            if (failure != null) throw failure
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(status!!).message("server error").body("{}".toResponseBody()).build()
        }.build()
        return VkAuthRefreshClient(context, http, session, mock(AppLogger::class.java), device, agent)
    }

    @Test fun exchangeTimeoutIsNotAuthRejected() = runBlocking {
        val result = client("exchange", null, null, SocketTimeoutException("timeout")).refresh("old")
        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(classifyRefreshFailures(listOf(result.exceptionOrNull())) is RefreshOutcome.Transient)
    }

    @Test fun serverErrorOnExchangeReceiptAndCheckinIsTransient() = runBlocking {
        for ((exchange, receipt) in listOf("exchange" to null, null to "receipt", null to null)) {
            val result = client(exchange, receipt, 503, null).refresh("old")
            assertTrue(result.exceptionOrNull() is IOException)
            assertTrue(classifyRefreshFailures(listOf(result.exceptionOrNull())) is RefreshOutcome.Transient)
        }
        val registerFailure = client(null, null, 503, null, cachedCheckin = true).refresh("old")
        assertTrue(registerFailure.exceptionOrNull() is IOException)
        assertTrue(classifyRefreshFailures(listOf(registerFailure.exceptionOrNull())) is RefreshOutcome.Transient)
    }
}
