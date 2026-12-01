package com.katplus.app.data.session

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.katplus.app.data.log.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Username+password login against VK OAuth, mimicking the Kate Mobile Android
 * client. The reason we impersonate Kate (not the official VK app) is the
 * `audio.*` API surface — VK locks audio methods to a small allowlist of
 * client_ids; Kate's id is the long-standing tested choice.
 *
 * Flow:
 *  1. POST `oauth.vk.com/token?grant_type=password&...`
 *  2. Server responds with one of:
 *      - `{access_token, user_id, expires_in}` → success, store + return
 *      - `{error: need_validation, validation_sid, phone_mask, …}` → 2FA
 *      - `{error: need_captcha, captcha_sid, captcha_img}` → captcha
 *      - `{error: invalid_request, error_type: username_or_password_is_incorrect}`
 *      - `{error: invalid_client, …}` → blocked / banned
 *  3. On 2FA, the user types an SMS/app code and we re-call with `&code=…`.
 *  4. On captcha, the user types the displayed text and we re-call with
 *     `&captcha_sid=…&captcha_key=…`.
 *
 * The client is stateless: each retry call carries the credentials forward;
 * we don't keep the password resident across calls.
 */
@Singleton
class VkAuthLoginClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val userSession: UserSession,
    private val authRefreshClient: VkAuthRefreshClient,
    private val appLogger: AppLogger,
    private val deviceIdProvider: VkDeviceIdProvider,
    private val userAgentProvider: VkUserAgentProvider
) {
    private val gson = Gson()

    /** What the caller must do next. Drives the auth UI state machine. */
    sealed class LoginOutcome {
        data class Success(val token: String, val userId: Long, val expiresInSec: Long) : LoginOutcome()
        data class NeedSms(val validationSid: String, val phoneMask: String?, val validationType: String?) : LoginOutcome()
        data class NeedCaptcha(val captchaSid: String, val captchaImg: String) : LoginOutcome()
        data class WrongCredentials(val message: String) : LoginOutcome()
        data class Blocked(val message: String) : LoginOutcome()
        data class IoFailure(val message: String) : LoginOutcome()
    }

    /** Initial username/password attempt. */
    suspend fun login(username: String, password: String): LoginOutcome =
        request(buildBaseParams(username, password))

    /** Retry after the user typed the 2FA SMS / authenticator code. */
    suspend fun loginWithSmsCode(
        username: String,
        password: String,
        code: String
    ): LoginOutcome =
        request(buildBaseParams(username, password) + ("code" to code))

    /** Retry after the user solved the captcha. */
    suspend fun loginWithCaptcha(
        username: String,
        password: String,
        captchaSid: String,
        captchaKey: String,
        smsCode: String? = null
    ): LoginOutcome {
        val extra = mutableMapOf("captcha_sid" to captchaSid, "captcha_key" to captchaKey)
        if (!smsCode.isNullOrBlank()) extra["code"] = smsCode
        return request(buildBaseParams(username, password) + extra)
    }

    private fun buildBaseParams(username: String, password: String): Map<String, String> = mapOf(
        "grant_type" to "password",
        "client_id" to VK_CLIENT_ID,
        "client_secret" to VK_CLIENT_SECRET,
        "username" to username,
        "password" to password,
        "2fa_supported" to "1",
        "scope" to "all",
        "v" to "5.131",
        // Dynamic device_id matches what the official app produces from
        // android_id + MD5(Build.*); a hard-coded constant gets a freshly-
        // issued token invalidated almost immediately by VK's anti-bot.
        "device_id" to deviceIdProvider.get(),
        "libverify_support" to "1",
        "force_sms" to "1",
        "lang" to "ru"
    )

    private suspend fun request(params: Map<String, String>): LoginOutcome = withContext(Dispatchers.IO) {
        // POST body keeps the password out of the URL — proxies, CDN access logs,
        // and our own DEBUG OkHttp interceptor only see the path.
        val form = FormBody.Builder().apply {
            for ((k, v) in params) add(k, v)
        }.build()
        val req = Request.Builder()
            .url("https://oauth.vk.com/token")
            .post(form)
            .header("User-Agent", userAgentProvider.userAgent())
            // The official app's global OkHttp interceptor (`xsna/b140.java`)
            // adds these to every VK request, including /token. Without them
            // VK's anti-bot serves degraded responses (captcha-not-supported,
            // immediately-expired tokens).
            .header("X-VK-Android-Client", "new")
            .header("X-Get-Processing-Time", "1")
            .header("Accept", "application/json")
            .build()

        try {
            okHttpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string()
                if (body.isNullOrBlank()) {
                    appLogger.w(TAG, "login: empty body http=${resp.code}")
                    return@withContext LoginOutcome.IoFailure("empty response (http ${resp.code})")
                }
                parseResponse(body)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "login: network failure", e)
            LoginOutcome.IoFailure(e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun parseResponse(body: String): LoginOutcome {
        val json = try {
            gson.fromJson(body, JsonObject::class.java)
        } catch (e: Exception) {
            appLogger.w(TAG, "login: malformed JSON", e)
            return LoginOutcome.IoFailure("VK ответил мусором")
        }

        // Success path
        val token = json.get("access_token")?.takeIf { !it.isJsonNull }?.asString
        if (!token.isNullOrBlank()) {
            val userId = json.get("user_id")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
            val expires = json.get("expires_in")?.takeIf { !it.isJsonNull }?.asLong ?: 86_400L
            // VK includes one of these alongside access_token when the grant
            // succeeds — capture whichever is present so the next refresh can
            // go through `auth.refreshTokens` instead of the FCM-receipt path.
            val exchangeToken = json.get("exchange_token")?.takeIf { !it.isJsonNull }?.asString
                ?: json.get("webview_refresh_token")?.takeIf { !it.isJsonNull }?.asString
            val createdMs = System.currentTimeMillis()
            // F-A1 (review 1_V14): never persist "0" as the user id. A missing
            // `user_id` must stay "unknown" (null): "0" used to count as a real
            // id in isAccountChanged, so the first later write with a real id
            // wiped the rotator (K-05) as if the account had changed. VK ids
            // start at 1, so `userId > 0` is exactly "parsed a real id".
            userSession.setTokens(
                accessToken = token,
                userId = SessionTokens.normalizeUserId(userId),
                createdAtMs = createdMs,
                exchangeToken = exchangeToken
            )
            // Don't preemptively reset the FCM receipt — we now have a fresh
            // exchange_token, the legacy auth.refreshToken (singular) path
            // is a fallback and its cached receipt is still valid for the
            // next user. Calling resetReceipt() here previously deadlocked
            // when a concurrent refresh() was holding the same Mutex.
            appLogger.i(TAG, "login: success userId=$userId expires=${expires}s exchange=${exchangeToken?.length ?: 0}")
            return LoginOutcome.Success(token, userId, expires)
        }

        val error = json.get("error")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val description = json.get("error_description")?.takeIf { !it.isJsonNull }?.asString.orEmpty()

        when (error) {
            "need_validation" -> {
                val validationSid = json.get("validation_sid")?.asString.orEmpty()
                val phoneMask = json.get("phone_mask")?.takeIf { !it.isJsonNull }?.asString
                val validationType = json.get("validation_type")?.takeIf { !it.isJsonNull }?.asString
                appLogger.i(TAG, "login: need 2FA type=$validationType")
                return LoginOutcome.NeedSms(validationSid, phoneMask, validationType)
            }
            "need_captcha" -> {
                val sid = json.get("captcha_sid")?.asString.orEmpty()
                val img = json.get("captcha_img")?.asString.orEmpty()
                // Truncated sid only — full value combined with a network leak
                // could let an attacker replay the captcha bypass.
                appLogger.i(TAG, "login: need captcha sid=…${sid.takeLast(4)}")
                return LoginOutcome.NeedCaptcha(sid, img)
            }
            "invalid_request", "invalid_client" -> {
                val errType = json.get("error_type")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                // F-A4 (review 1_V14): branch order lives in [LoginErrorRules]
                // (pure, unit-tested; mirrors desktop VkAuthClient).
                return when (LoginErrorRules.classifyInvalidRequest(errType, description)) {
                    LoginErrorRules.Kind.WRONG_CODE ->
                        LoginOutcome.WrongCredentials("Неверный код подтверждения")
                    LoginErrorRules.Kind.WRONG_CREDENTIALS ->
                        LoginOutcome.WrongCredentials("Неверный логин или пароль")
                    LoginErrorRules.Kind.BLOCKED ->
                        LoginOutcome.Blocked(description.ifBlank { "VK отклонил запрос: $error" })
                }
            }
            else -> {
                // Do NOT echo the raw body — VK occasionally reflects request
                // params in its error responses and we don't want the password
                // landing in app_log.txt or logcat.
                appLogger.w(TAG, "login: unknown error=$error desc=$description")
                return LoginOutcome.Blocked(description.ifBlank { "Ошибка VK: $error" })
            }
        }
    }

    private companion object {
        const val TAG = "VkAuthLogin"

        // Reverse-engineered from the official com.vkontakte.android manifest
        // (`reverse/vk_official/base.apk` → AndroidManifest.xml meta-data
        // `api_id`, `api_secret`). Numerically identical to Kate Mobile, but
        // we now pair them with the genuine UA + dynamic device_id, so VK's
        // anti-bot sees consistent fingerprints across login and API calls.
        const val VK_CLIENT_ID = "2274003"
        const val VK_CLIENT_SECRET = "hHbZxrka2uZ6jB1inYsH"
    }
}
