package com.katplus.app.data.session

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import java.security.SecureRandom
import java.util.zip.GZIPOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Self-contained VK token refresh that does not require reading prefs of the
 * official VK Android app (that path is fragile — VK's own token there can
 * already be expired). Implements the same dance Kate Mobile / vodka2 use:
 *
 *   1. Android checkin: POST gzip protobuf to https://android.clients.google.com/checkin
 *      → returns (AID, securityToken).
 *   2. GCM register3: POST form data to https://android.clients.google.com/c2dm/register3
 *      authenticated as "AidLogin <aid>:<securityToken>", subscribed to VK's
 *      sender ID (54740537194). Response payload is `…|ID|1|:<receipt>`.
 *   3. auth.refreshToken: GET https://api.vk.com/method/auth.refreshToken with
 *      ?access_token=<old>&receipt=<receipt>&v=5.95 → response.token = new token.
 *
 * Steps 1+2 produce a stable receipt that we cache in SharedPreferences and
 * reuse for subsequent refreshes — only step 3 runs on every expiry.
 *
 * The receipt is a Google FCM registration string, not a VK secret, so storing
 * it locally is fine.
 */
@Singleton
class VkAuthRefreshClient @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val userSession: UserSession,
    private val appLogger: com.katplus.app.data.log.AppLogger,
    private val deviceIdProvider: VkDeviceIdProvider,
    private val userAgentProvider: VkUserAgentProvider
) {
    private val prefs: SharedPreferences = context.getSharedPreferences("vk_auth_cache", Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val gson = Gson()

    /**
     * Attempts to swap an expired token for a fresh one without any UI.
     * Returns a success or failure result. Transport failures are preserved as
     * IOExceptions so callers do not mistake them for authorization rejection.
     *
     * [oldToken] must be the token the FAILED request actually carried, not a
     * re-read of the session after the failure.
     */
    suspend fun refresh(oldToken: String): Result<TokenSnapshot> = mutex.withLock {
        withContext(Dispatchers.IO) {
            // N parallel requests that all hit TokenInvalid queue up here. The
            // first one refreshes; the rest must NOT refresh again — each extra
            // auth.refreshTokens rotates the exchange token once more for
            // nothing (and the FCM path would feed VK an already-replaced
            // token). If the session moved on while we waited, the dead token
            // has been replaced already: hand the current one back.
            val current = userSession.getToken()
            if (!current.isNullOrBlank() && current != oldToken) {
                appLogger.i(TAG, "refresh: token already rotated by a concurrent refresh, reusing it")
                return@withContext Result.success(
                    TokenSnapshot(
                        accessToken = current,
                        userId = userSession.getUserId()?.toLongOrNull() ?: 0L,
                        createdMs = userSession.getTokenCreatedAt()
                    )
                )
            }
            try {
                // PRIMARY: `auth.refreshTokens` (plural) with the exchange_token
                // captured at login. This is what the official VK app (8.174.x,
                // class `xsna/ay50.java`) uses. Doesn't need the FCM receipt
                // dance and works regardless of the access_token's age.
                val exchangeToken = userSession.getExchangeToken()
                if (!exchangeToken.isNullOrBlank()) {
                    val viaExchange = doRefreshTokens(exchangeToken)
                    if (viaExchange != null) return@withContext Result.success(viaExchange)
                    appLogger.w(TAG, "auth.refreshTokens path failed, falling back to FCM receipt")
                }

                // Pre-flight for the legacy path: VK rejects `auth.refreshToken`
                // (singular, FCM-receipt-based) on tokens that are too far past
                // expiry. No point burning a Google checkin round-trip then.
                val tokenCreatedMs = userSession.getTokenCreatedAt()
                if (tokenCreatedMs > 0L) {
                    val ageMs = System.currentTimeMillis() - tokenCreatedMs
                    if (ageMs > TOKEN_REFRESH_WINDOW_MS) {
                        val msg = "token age ${ageMs / 60_000}m exceeds refresh window ${TOKEN_REFRESH_WINDOW_MS / 60_000}m — skipping FCM-receipt refresh"
                        appLogger.w(TAG, msg)
                        return@withContext Result.failure<TokenSnapshot>(IllegalStateException(msg))
                    }
                }

                val attempt1 = doRefresh(oldToken, forceFreshReceipt = false)
                if (attempt1 != null) return@withContext Result.success(attempt1)

                // First attempt failed. The most common failure mode is a stale
                // receipt (Google invalidates them server-side after weeks); blow
                // away the cache and try once more with a fresh checkin+register3.
                appLogger.w(TAG, "first refresh attempt failed; reissuing receipt")
                clearReceiptCacheLocked()
                val attempt2 = doRefresh(oldToken, forceFreshReceipt = true)
                if (attempt2 != null) return@withContext Result.success(attempt2)

                Result.failure<TokenSnapshot>(IllegalStateException("auth.refreshToken не вернул новый токен после reissue receipt"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                appLogger.e(TAG, "refresh failed", e)
                Result.failure(e)
            }
        }
    }

    /**
     * Calls `auth.refreshTokens` (plural — note the trailing s) the way the
     * stock VK app does in `xsna/ay50.java`. Pre-conditions: we have a stored
     * exchange_token from the original login. Returns null on rejection;
     * transport errors propagate as IOException to preserve the session.
     */
    private fun doRefreshTokens(exchangeToken: String): TokenSnapshot? {
        // Sign exactly like MusicRepositoryImpl: MD5(/method/<m>?<sorted>&secret).
        val params = sortedMapOf(
            "active_index" to "0",
            "client_id" to VK_CLIENT_ID,
            "client_secret" to VK_CLIENT_SECRET,
            "device_id" to deviceIdProvider.get(),
            "exchange_tokens" to exchangeToken,
            "https" to "1",
            "lang" to "ru",
            "scope" to "all",
            "v" to "5.131"
        )
        val sortedQuery = params.entries.joinToString("&") { "${it.key}=${it.value}" }
        val sig = md5Hex("/method/auth.refreshTokens?$sortedQuery$VK_CLIENT_SECRET")
        val builder = FormBody.Builder()
        for ((k, v) in params) builder.add(k, v)
        builder.add("sig", sig)
        val req = Request.Builder()
            .url("https://api.vk.com/method/auth.refreshTokens")
            .post(builder.build())
            .header("User-Agent", userAgentProvider.userAgent())
            .header("X-VK-Android-Client", "new")
            .header("X-Get-Processing-Time", "1")
            .build()
        return try {
            okHttpClient.newCall(req).execute().use { resp ->
                throwOnTransientHttpStatus(resp.code)
                val body = resp.body?.string()
                if (body.isNullOrBlank()) {
                    appLogger.w(TAG, "auth.refreshTokens empty body http=${resp.code}")
                    return@use null
                }
                val obj = gson.fromJson(body, JsonObject::class.java)
                val errorObj = obj?.getAsJsonObject("error")
                if (errorObj != null) {
                    val code = errorObj.get("error_code")?.asInt
                    val msg = errorObj.get("error_msg")?.asString.orEmpty()
                    appLogger.w(TAG, "auth.refreshTokens error code=$code msg=$msg")
                    return@use null
                }
                // Response shape: { "response": { "success": [{ "user_id":…, "access_token":"…", "exchange_token":"…" }], "errors": [] } }
                val first = obj?.getAsJsonObject("response")
                    ?.getAsJsonArray("success")
                    ?.takeIf { it.size() > 0 }
                    ?.get(0)?.asJsonObject
                val newAccess = first?.get("access_token")?.takeIf { !it.isJsonNull }?.asString
                val newExchange = first?.get("exchange_token")?.takeIf { !it.isJsonNull }?.asString
                val userId = first?.get("user_id")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
                if (newAccess.isNullOrBlank()) {
                    appLogger.w(TAG, "auth.refreshTokens missing access_token in response")
                    return@use null
                }
                val createdMs = System.currentTimeMillis()
                userSession.setTokens(
                    accessToken = newAccess,
                    userId = (userId.takeIf { it > 0 }?.toString()) ?: userSession.getUserId(),
                    createdAtMs = createdMs,
                    exchangeToken = newExchange
                )
                appLogger.i(TAG, "auth.refreshTokens ok userId=$userId rotatedExchange=${newExchange != null}")
                TokenSnapshot(newAccess, userId, createdMs)
            }
        } catch (e: IOException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "auth.refreshTokens failed", e)
            null
        }
    }

    private fun md5Hex(input: String): String =
        java.security.MessageDigest.getInstance("MD5").digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** Forces a fresh checkin+register3 round, discarding any cached receipt. */
    suspend fun resetReceipt() = mutex.withLock {
        clearReceiptCacheLocked()
        appLogger.i(TAG, "receipt cache cleared by external request")
    }

    private fun clearReceiptCacheLocked() {
        prefs.edit()
            .remove(KEY_AID)
            .remove(KEY_SECURITY_TOKEN)
            .remove(KEY_RECEIPT)
            .remove(KEY_RECEIPT_CREATED_AT)
            .apply()
    }

    /**
     * Single end-to-end attempt: ensure (or refresh) receipt, then call
     * auth.refreshToken. Returns a TokenSnapshot or null on rejection; transport errors propagate.
     * Errors are logged via [appLogger] so we have a paper trail in logs.txt.
     */
    private fun doRefresh(oldToken: String, forceFreshReceipt: Boolean): TokenSnapshot? {
        val receipt = ensureReceipt(forceFresh = forceFreshReceipt)
        if (receipt == null) {
            appLogger.w(TAG, "ensureReceipt returned null (forceFresh=$forceFreshReceipt)")
            return null
        }
        val refreshResult = callRefreshToken(oldToken, receipt)
        val newToken = refreshResult.token
        if (newToken == null) {
            // If VK explicitly says the receipt/auth is bad we want the caller
            // to retry once with a fresh receipt — surface that via the boolean.
            appLogger.w(TAG, "auth.refreshToken null token; vkErrorCode=${refreshResult.errorCode}")
            return null
        }
        if (newToken == oldToken) {
            appLogger.w(TAG, "auth.refreshToken returned unchanged token")
            return null
        }

        val createdMs = System.currentTimeMillis()
        userSession.setTokens(
            accessToken = newToken,
            userId = userSession.getUserId(),
            createdAtMs = createdMs
        )
        appLogger.i(TAG, "refresh ok, new token len=${newToken.length} (forceFreshReceipt=$forceFreshReceipt)")
        return TokenSnapshot(newToken, userSession.getUserId()?.toLongOrNull() ?: 0L, createdMs)
    }

    private fun ensureReceipt(forceFresh: Boolean): String? {
        if (!forceFresh) {
            val cached = prefs.getString(KEY_RECEIPT, null)?.takeIf { it.isNotBlank() }
            if (cached != null && !isReceiptStale()) {
                return cached
            }
            if (cached != null && isReceiptStale()) {
                appLogger.i(TAG, "receipt stale (>${RECEIPT_TTL_MS / 86_400_000L}d), reissuing")
            }
        }
        // Drop the stale row before re-issuing so a checkin failure doesn't leave
        // us using the old receipt indefinitely.
        clearReceiptCacheLocked()

        val authData = ensureCheckin() ?: return null
        val receipt = doGcmRegister(authData) ?: return null
        prefs.edit()
            .putString(KEY_RECEIPT, receipt)
            .putLong(KEY_RECEIPT_CREATED_AT, System.currentTimeMillis())
            .apply()
        appLogger.i(TAG, "receipt reissued (len=${receipt.length})")
        return receipt
    }

    private fun isReceiptStale(): Boolean {
        val createdAt = prefs.getLong(KEY_RECEIPT_CREATED_AT, 0L)
        if (createdAt <= 0L) return true // legacy row without timestamp — treat as stale
        return System.currentTimeMillis() - createdAt > RECEIPT_TTL_MS
    }

    private fun ensureCheckin(): CheckinAuth? {
        val cachedAid = prefs.getString(KEY_AID, null)
        val cachedTok = prefs.getString(KEY_SECURITY_TOKEN, null)
        if (!cachedAid.isNullOrBlank() && !cachedTok.isNullOrBlank()) {
            return CheckinAuth(cachedAid, cachedTok)
        }
        val fresh = doCheckin()
        if (fresh == null) {
            appLogger.w(TAG, "Google checkin failed")
            return null
        }
        prefs.edit()
            .putString(KEY_AID, fresh.aid)
            .putString(KEY_SECURITY_TOKEN, fresh.securityToken)
            .apply()
        appLogger.i(TAG, "Google checkin ok, aid=${fresh.aid.takeLast(4)}")
        return fresh
    }

    /**
     * Sends the (hardcoded vodka2) gzip-encoded CheckinRequest protobuf and
     * parses two fixed64 fields out of the response: 7=AID, 8=securityToken.
     * Both are returned as decimal strings (Google IDs can exceed Long.MAX_VALUE
     * if interpreted unsigned, so we keep them as strings end-to-end).
     */
    private fun doCheckin(): CheckinAuth? {
        val gzipped = gzip(CHECKIN_REQUEST_PROTOBUF)
        val request = Request.Builder()
            .url("https://android.clients.google.com/checkin")
            .post(gzipped.toRequestBody("application/x-protobuffer".toMediaType()))
            .header("Content-Encoding", "gzip")
            .header("User-Agent", GCM_USER_AGENT)
            .build()
        return try {
            okHttpClient.newCall(request).execute().use { resp ->
                throwOnTransientHttpStatus(resp.code)
                if (!resp.isSuccessful) {
                    appLogger.w(TAG, "checkin HTTP ${resp.code}")
                    return@use null
                }
                val body = resp.body?.bytes() ?: return@use null
                parseCheckinResponse(body)
            }
        } catch (e: IOException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "checkin failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * POST form to c2dm/register3 with AidLogin auth header. Response is
     * `tok=<receipt>` or `Error=…` on failure (and historically `…|ID|1|:<r>`
     * for some endpoints). We split on both possibilities to be safe.
     */
    private fun doGcmRegister(auth: CheckinAuth): String? {
        // X-appid: random 11-char base64-ish app instance id (per vodka2)
        val appId = randomString(11, APPID_ALPHABET)

        val form = FormBody.Builder()
            .add("X-scope", "GCM")
            .add("X-osv", "23")
            .add("X-subtype", VK_GCM_SENDER)
            .add("X-app_ver", "460")
            .add("X-kid", "|ID|1|")
            .add("X-appid", appId)
            .add("X-gmsv", "200313005")
            .add("X-cliv", "iid-12211000")
            .add("X-app_ver_name", "56 lite")
            .add("X-X-kid", "|ID|1|")
            .add("X-subscription", VK_GCM_SENDER)
            .add("X-X-subscription", VK_GCM_SENDER)
            .add("X-X-subtype", VK_GCM_SENDER)
            .add("app", "com.perm.kate_new_6")
            .add("sender", VK_GCM_SENDER)
            .add("device", auth.aid)
            .add("cert", "966882ba564c2619d55d0a9afd4327a38c327456")
            .add("app_ver", "460")
            .add("info", "U_ojcf1ahbQaUO6eTSP7b7WomakK_hY")
            .add("gcm_ver", "200313005")
            .add("plat", "0")
            .add("target_ver", "28")
            .build()

        val request = Request.Builder()
            .url("https://android.clients.google.com/c2dm/register3")
            .post(form)
            .header("Authorization", "AidLogin ${auth.aid}:${auth.securityToken}")
            .header("User-Agent", GCM_USER_AGENT)
            .build()

        return try {
            okHttpClient.newCall(request).execute().use { resp ->
                throwOnTransientHttpStatus(resp.code)
                val body = resp.body?.string()
                if (body == null) {
                    appLogger.w(TAG, "register3 empty body")
                    return@use null
                }
                if (body.startsWith("Error=")) {
                    // Just the error code, never the full body — successful
                    // responses contain the FCM receipt as `token=…` and a
                    // misclassified branch could leak it.
                    val code = body.substringAfter("Error=").substringBefore(';').take(40)
                    appLogger.w(TAG, "register3 error: $code")
                    return@use null
                }
                // vodka2 splits on '|ID|1|:' but newer responses just look like
                // 'token=<receipt>'. Handle both.
                val byPipe = body.split("|ID|1|:")
                if (byPipe.size >= 2) byPipe[1].trim()
                else if (body.startsWith("token=")) body.removePrefix("token=").trim()
                else null
            }
        } catch (e: IOException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "register3 failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * Returns both the parsed token (or null) and the VK error_code if present.
     * Caller uses the error code to decide whether a receipt re-issue might
     * help (codes 5 / 15 / 100 historically clear up after reissuing).
     */
    private fun callRefreshToken(oldToken: String, receipt: String): RefreshCallResult {
        // POST body, NOT GET query: VK accepts both, and the body keeps the
        // access_token out of the URL line. Proxies, the OS connection log,
        // and our DEBUG OkHttp interceptor (which only redacts query strings
        // for stripped-path logging) all stop seeing the secret this way.
        val form = FormBody.Builder()
            .add("access_token", oldToken)
            .add("receipt", receipt)
            .add("v", "5.95")
            .build()
        val request = Request.Builder()
            .url("https://api.vk.com/method/auth.refreshToken")
            .post(form)
            .header("User-Agent", VK_USER_AGENT)
            .build()
        return try {
            okHttpClient.newCall(request).execute().use { resp ->
                throwOnTransientHttpStatus(resp.code)
                val body = resp.body?.string()
                if (body.isNullOrBlank()) {
                    appLogger.w(TAG, "auth.refreshToken empty body, http=${resp.code}")
                    return@use RefreshCallResult(null, null)
                }
                val obj = gson.fromJson(body, JsonObject::class.java)
                val errorObj = obj?.getAsJsonObject("error")
                if (errorObj != null) {
                    val code = errorObj.get("error_code")?.asInt
                    val msg = errorObj.get("error_msg")?.asString.orEmpty()
                    appLogger.w(TAG, "auth.refreshToken error code=$code msg=$msg")
                    return@use RefreshCallResult(null, code)
                }
                val token = obj?.getAsJsonObject("response")?.get("token")?.asString
                RefreshCallResult(token, null)
            }
        } catch (e: IOException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "auth.refreshToken failed", e)
            RefreshCallResult(null, null)
        }
    }

    private data class RefreshCallResult(val token: String?, val errorCode: Int?)

    private fun gzip(payload: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(payload) }
        return baos.toByteArray()
    }

    private fun randomString(length: Int, alphabet: String): String {
        val rnd = SecureRandom()
        val sb = StringBuilder(length)
        repeat(length) { sb.append(alphabet[rnd.nextInt(alphabet.length)]) }
        return sb.toString()
    }

    /**
     * Walks the protobuf response varint-by-varint looking for fixed64 fields
     * 7 (AID) and 8 (securityToken). Modeled after vodka2's SmallProtobufHelper.
     */
    // F-A5: internal so the garbage-protobuf regression tests can drive the
    // parser directly (same rule as the C# side: malformed input = null, never
    // a loop or an exception).
    internal fun parseCheckinResponse(data: ByteArray): CheckinAuth? {
        var pos = 0
        var aid: String? = null
        var securityToken: String? = null
        while (pos < data.size) {
            val tagStart = pos
            val (tag, after) = readVarint(data, pos) ?: return null
            pos = after
            val wireType = (tag and 0x7L).toInt()
            val fieldNum = (tag shr 3).toInt()
            when (wireType) {
                0 -> { // varint
                    val (_, np) = readVarint(data, pos) ?: return null
                    pos = np
                }
                1 -> { // fixed64
                    if (pos + 8 > data.size) return null
                    val value = readFixed64Unsigned(data, pos)
                    pos += 8
                    when (fieldNum) {
                        FIELD_AID -> aid = value
                        FIELD_SECURITY_TOKEN -> securityToken = value
                    }
                    if (aid != null && securityToken != null) {
                        return CheckinAuth(aid, securityToken)
                    }
                }
                2 -> { // length-delimited
                    val (len, np) = readVarint(data, pos) ?: return null
                    // F-A5, mirror of the C# reader (VkTokenRefresher
                    // parseCheckinResponse): guard BEFORE trusting the length.
                    // A garbage varint cast to Int becomes negative and moves
                    // pos BACKWARD, looping forever over the same bytes.
                    if (len < 0L || len > (data.size - np).toLong()) return null
                    pos = np + len.toInt()
                }
                5 -> { // fixed32
                    if (data.size - pos < 4) return null
                    pos += 4
                }
                else -> {
                    appLogger.w(TAG, "unknown wire type $wireType at $tagStart")
                    return null
                }
            }
        }
        return if (aid != null && securityToken != null) CheckinAuth(aid, securityToken) else null
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int>? {
        var num = 0L
        var shift = 0
        var i = start
        while (i < data.size) {
            val b = data[i].toInt() and 0xFF
            num = num or ((b and 0x7F).toLong() shl shift)
            i++
            if (b and 0x80 == 0) return num to i
            shift += 7
            if (shift > 63) return null
        }
        return null
    }

    /**
     * Reads 8 little-endian bytes and returns the unsigned 64-bit value as a
     * decimal string. Google AIDs and security tokens routinely exceed
     * Long.MAX_VALUE, so we deliberately avoid signed-Long arithmetic.
     */
    private fun readFixed64Unsigned(data: ByteArray, pos: Int): String {
        // Build BigInteger by stitching two 32-bit halves
        var lo = 0L
        var hi = 0L
        for (i in 0 until 4) lo = lo or ((data[pos + i].toLong() and 0xFFL) shl (8 * i))
        for (i in 0 until 4) hi = hi or ((data[pos + 4 + i].toLong() and 0xFFL) shl (8 * i))
        // Combine into BigInteger to handle the unsigned case faithfully.
        val combined = java.math.BigInteger.valueOf(hi).shiftLeft(32).or(java.math.BigInteger.valueOf(lo))
        return combined.toString()
    }

    internal data class CheckinAuth(val aid: String, val securityToken: String)

    companion object {
        private const val TAG = "VkAuthRefreshClient"
        private const val KEY_AID = "google_aid"
        private const val KEY_SECURITY_TOKEN = "google_security_token"
        private const val KEY_RECEIPT = "vk_gcm_receipt"

        // VK's GCM sender ID (used by both the official VK Android app and Kate).
        // Receipt issued for this sender is what auth.refreshToken validates.
        private const val VK_GCM_SENDER = "54740537194"

        private const val GCM_USER_AGENT = "Android-GCM/1.5 (generic_x86 KK)"
        // Used only by the legacy FCM-receipt path (auth.refreshToken singular).
        // The new auth.refreshTokens path uses [VkUserAgentProvider] dynamically.
        private const val VK_USER_AGENT =
            "KateMobileAndroid/56 lite-460 (Android 4.4.2; SDK 19; x86; unknown Android SDK built for x86; en)"

        // Same ids as VkAuthLoginClient — kept in sync because both flows hit
        // VK's auth surface and a mismatch is what we're trying to avoid.
        private const val VK_CLIENT_ID = "2274003"
        private const val VK_CLIENT_SECRET = "hHbZxrka2uZ6jB1inYsH"

        private const val APPID_ALPHABET =
            "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ_-"

        // CheckinRequest protobuf field numbers we care about in the response.
        private const val FIELD_AID = 7
        private const val FIELD_SECURITY_TOKEN = 8

        private const val KEY_RECEIPT_CREATED_AT = "vk_gcm_receipt_created_at"
        /** How long we trust a cached receipt before forcing a re-issue. Google
         *  typically invalidates them after weeks of inactivity, so 14 days is a
         *  safe upper bound. */
        private const val RECEIPT_TTL_MS = 14L * 24 * 3600 * 1000

        /** Hard ceiling on how old the access_token can be before VK refuses to
         *  refresh it (error_code=5). VK's grace window is roughly 1 hour past
         *  the 3-hour life, so 4 hours is the wall. We use 3.75h to leave room
         *  for clock skew. */
        private const val TOKEN_REFRESH_WINDOW_MS = 3L * 3600 * 1000 + 45L * 60 * 1000

        /**
         * Hardcoded gzip-able CheckinRequest payload — exactly what vodka2 sends
         * (generic x86 + emulator-style fingerprint). Google answers with our
         * AID/securityToken pair regardless of the device specs we claim.
         */
        private val CHECKIN_REQUEST_PROTOBUF: ByteArray =
            hexToBytes(
                "10001a2a312d3932396130646361306565653535353133323830313731613835383564613764636433373030663822e3010abf010a4567656e657269635f7838362f676f6f676c655f73646b5f7838362f67656e657269635f7838363a342e342e322f4b4b2f333037393138333a656e672f746573742d6b657973120672616e6368751a0b67656e657269635f7838362a07756e6b6e6f776e320e616e64726f69642d676f6f676c654085b586064a0b67656e657269635f78383650135a19416e64726f69642053444b206275696c7420666f72207838366207756e6b6e6f776e6a0e676f6f676c655f73646b5f7838367000100032063331303236303a06333130323630420b6d6f62696c653a4c54453a48003205656e5f555338f0b4dfa6b99ab8838e01520f3335383234303035313131313131305a006210416d65726963612f4e65775f596f726b70037a1c37315136526e3244445a6c317a50445661616545484974642b59673da00100b00100"
            )

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = ((Character.digit(hex[2 * i], 16) shl 4) or
                    Character.digit(hex[2 * i + 1], 16)).toByte()
            }
            return out
        }
    }
}
