package com.katplus.app.data.remote

import android.util.Log
import com.google.gson.Gson
import com.vkontakte.music.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class NativeVkClient {
    private val TAG = "NativeVkClient"
    private val gson = Gson()

    init {
        // K-11: the spoofing .so is excluded from the APK by default
        // (-PincludeTlsSpoof=true opts in). Skip loading entirely when the
        // build did not package it — and still survive a stripped package.
        if (BuildConfig.INCLUDE_TLS_SPOOF) {
            try {
                System.loadLibrary("vk_tls_spoof")
                Log.d(TAG, "Native library libvk_tls_spoof.so loaded successfully")
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Failed to load native library libvk_tls_spoof.so: ${e.message}")
            }
        }
    }

    /**
     * Native method to perform the request using uTLS for TLS spoofing.
     * The headers are passed as a JSON string.
     */
    private external fun ExecuteRequest(
        url: String,
        method: String,
        headersJson: String,
        body: String?
    ): String

    /**
     * Performs a network request via the native Go engine.
     * Returns the response body as a string, or null if the request failed.
     */
    suspend fun performRequest(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: String? = null
    ): String? = withContext(Dispatchers.IO) {
        try {
            val headersJson = gson.toJson(headers)
            val result = ExecuteRequest(url, method, headersJson, body)

            // The native Go engine returns a JSON string like {"status": 200, "body": "..."}
            // We need to parse this to extract the actual response body.
            parseNativeResponse(result)
        } catch (e: UnsatisfiedLinkError) {
            // K-11: the library is not packaged in default builds; an external
            // native call without it throws an Error, not an Exception.
            Log.e(TAG, "vk_tls_spoof not present in this build (K-11)")
            null
        } catch (e: Exception) {
            Log.e(TAG, "Error performing native request: ${e.message}")
            null
        }
    }

    private fun parseNativeResponse(result: String): String? {
        return try {
            val response = gson.fromJson(result, NativeResponse::class.java)
            if (response.status in 200..299) {
                response.body
            } else {
                Log.e(TAG, "Native request failed with status: ${response.status}")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing native response: ${e.message}")
            null
        }
    }

    private data class NativeResponse(
        val status: Int,
        val body: String
    )
}
