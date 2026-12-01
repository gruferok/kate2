package com.katplus.app.data.gdrive

import com.katplus.app.data.log.AppLogger
import com.katplus.app.data.session.AppSettings
import com.vkontakte.music.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages bootstrap fetch and access-token lifecycle for the zero-setup Drive integration.
 *
 * Bootstrap flow:
 *   1. On cold start (or after invalid_grant), fetch the public bootstrap.json from
 *      BuildConfig.EMO_BOOTSTRAP_URL (Anyone-with-link public file).
 *   2. Cache the parsed credentials in SharedPreferences via AppSettings.
 *   3. Use the cached refresh_token to obtain a short-lived access token.
 *   4. On invalid_grant: discard cached access token, re-fetch bootstrap, retry once.
 *
 * If BuildConfig.EMO_BOOTSTRAP_URL is blank, every method is a graceful no-op.
 */
@Singleton
class GDriveAuth @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val appSettings: AppSettings,
    private val logger: AppLogger
) {
    private val mutex = Mutex()

    val isConfigured: Boolean
        get() = BuildConfig.EMO_BOOTSTRAP_URL.isNotBlank()

    /**
     * Executes [block] with a valid access token.
     * Handles 401/invalid_grant by re-fetching bootstrap and retrying once.
     * Returns null without executing [block] if the subsystem is not configured.
     */
    suspend fun <T> withAccessToken(block: suspend (token: String) -> T): T? {
        if (!isConfigured) return null
        val token = ensureAccessToken(forceBootstrap = false) ?: return null
        return try {
            block(token)
        } catch (e: InvalidGrantException) {
            logger.w(TAG, "invalid_grant — re-fetching bootstrap and retrying")
            val refreshed = ensureAccessToken(forceBootstrap = true) ?: return null
            block(refreshed)
        }
    }

    /**
     * Returns a valid access token, refreshing if expired.
     * If [forceBootstrap] is true, discards cached credentials and re-fetches bootstrap first.
     *
     * Two-phase locking: the cached-token fast path is lock-free so a poller
     * cycle that has a valid token doesn't block the UI's "Check now" button
     * (or vice versa) on a refresh that's hitting the network. Only the
     * actual refresh serializes through [mutex] (double-checked inside).
     */
    suspend fun ensureAccessToken(forceBootstrap: Boolean): String? {
        if (!forceBootstrap) {
            val stored = appSettings.gdriveAccessToken.value
            val expiresAt = appSettings.gdriveTokenExpiresAt.value
            if (stored.isNotBlank() && System.currentTimeMillis() < expiresAt) {
                return stored
            }
        }
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                if (forceBootstrap) {
                    appSettings.clearGdriveRuntimeTokens()
                }
                // Re-check after acquiring the lock — a parallel caller may
                // have refreshed the token while we were queued.
                val stored = appSettings.gdriveAccessToken.value
                val expiresAt = appSettings.gdriveTokenExpiresAt.value
                if (stored.isNotBlank() && System.currentTimeMillis() < expiresAt) {
                    return@withContext stored
                }

                val creds = resolveBootstrapCredentials() ?: return@withContext null
                exchangeRefreshToken(creds)
            }
        }
    }

    private suspend fun resolveBootstrapCredentials(): BootstrapCredentials? {
        val cached = appSettings.gdriveLastBootstrapJson.value
        if (cached.isNotBlank()) {
            parseBootstrap(cached)?.let { return it }
        }
        return fetchBootstrap()
    }

    private suspend fun fetchBootstrap(): BootstrapCredentials? {
        val url = BuildConfig.EMO_BOOTSTRAP_URL
        if (url.isBlank()) return null
        return try {
            val request = Request.Builder().url(url).get().build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    logger.w(TAG, "Bootstrap fetch failed: ${response.code}")
                    return null
                }
                val body = response.body?.string() ?: return null
                val creds = parseBootstrap(body)
                if (creds != null) {
                    appSettings.setGdriveLastBootstrapJson(body)
                }
                creds
            }
        } catch (e: Exception) {
            logger.w(TAG, "Bootstrap fetch exception: ${e.message}")
            null
        }
    }

    private fun parseBootstrap(json: String): BootstrapCredentials? {
        return try {
            val obj = JSONObject(json)
            val clientId = obj.optString("client_id").takeIf { it.isNotBlank() } ?: return null
            val clientSecret = obj.optString("client_secret").takeIf { it.isNotBlank() } ?: return null
            val refreshToken = obj.optString("refresh_token").takeIf { it.isNotBlank() } ?: return null
            BootstrapCredentials(clientId, clientSecret, refreshToken)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun exchangeRefreshToken(creds: BootstrapCredentials): String? {
        val body = "client_id=${encode(creds.clientId)}" +
            "&client_secret=${encode(creds.clientSecret)}" +
            "&refresh_token=${encode(creds.refreshToken)}" +
            "&grant_type=refresh_token"

        val request = Request.Builder()
            .url("https://oauth2.googleapis.com/token")
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()

        return try {
            okHttpClient.newCall(request).execute().use { response ->
                val responseBody = response.body?.string() ?: ""
                val json = runCatching { JSONObject(responseBody) }.getOrNull()
                val error = json?.optString("error")

                if (error == "invalid_grant") {
                    appSettings.setGdriveLastBootstrapJson("")
                    appSettings.clearGdriveRuntimeTokens()
                    throw InvalidGrantException()
                }

                if (!response.isSuccessful || json == null) {
                    logger.w(TAG, "Token exchange failed: ${response.code}")
                    return null
                }

                val accessToken = json.optString("access_token").takeIf { it.isNotBlank() }
                    ?: return null
                val expiresIn = json.optLong("expires_in", 3600L)
                val expiresAt = System.currentTimeMillis() + (expiresIn - 60L) * 1000L

                appSettings.setGdriveAccessToken(accessToken)
                appSettings.setGdriveTokenExpiresAt(expiresAt)
                accessToken
            }
        } catch (e: InvalidGrantException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Token exchange network error: ${e.message}")
            null
        }
    }

    private data class BootstrapCredentials(
        val clientId: String,
        val clientSecret: String,
        val refreshToken: String
    )

    class InvalidGrantException : Exception("invalid_grant")

    companion object {
        private const val TAG = "GDriveAuth"
        private fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
    }
}
