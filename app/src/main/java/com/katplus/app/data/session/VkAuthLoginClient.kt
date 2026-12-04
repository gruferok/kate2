package com.katplus.app.data.session

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.katplus.app.data.log.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Username+password login against VK OAuth (`oauth.vk.com/token`), plus
 * rate-limit / `need_validation` (`redirect_uri`) handoff to the in-app VK ID
 * WebView OAuth flow when VK restricts direct password grants.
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
    private val authOkHttpClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .callTimeout(AUTH_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    /** What the caller must do next. Drives the auth UI state machine. */
    sealed class LoginOutcome {
        data class Success(val token: String, val userId: Long, val expiresInSec: Long) : LoginOutcome()
        data class NeedSms(
            val validationSid: String,
            val phoneMask: String?,
            val validationType: String?,
            val redirectUri: String? = null
        ) : LoginOutcome()
        data class NeedCaptcha(val captchaSid: String, val captchaImg: String) : LoginOutcome()
        data class NeedBrowserAuth(val redirectUri: String, val message: String) : LoginOutcome()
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
        code: String,
        validationSid: String? = null
    ): LoginOutcome {
        val extra = mutableMapOf("code" to code.trim())
        if (!validationSid.isNullOrBlank()) extra["validation_sid"] = validationSid.trim()
        return request(buildBaseParams(username, password) + extra)
    }

    /** Retry after the user solved the captcha. */
    suspend fun loginWithCaptcha(
        username: String,
        password: String,
        captchaSid: String,
        captchaKey: String,
        smsCode: String? = null,
        validationSid: String? = null
    ): LoginOutcome {
        val extra = mutableMapOf("captcha_sid" to captchaSid, "captcha_key" to captchaKey.trim())
        if (!smsCode.isNullOrBlank()) extra["code"] = smsCode.trim()
        if (!validationSid.isNullOrBlank()) extra["validation_sid"] = validationSid.trim()
        return request(buildBaseParams(username, password) + extra)
    }

    internal fun buildBaseParams(username: String, password: String): Map<String, String> = mapOf(
        "grant_type" to "password",
        "client_id" to VK_CLIENT_ID,
        "client_secret" to VK_CLIENT_SECRET,
        "username" to normalizeLoginInput(username),
        "password" to password,
        "2fa_supported" to "1",
        "scope" to "all",
        "v" to "5.131",
        "device_id" to deviceIdProvider.get(),
        "lang" to "ru"
    )

    private suspend fun request(params: Map<String, String>): LoginOutcome = withContext(Dispatchers.IO) {
        val form = FormBody.Builder().apply {
            for ((k, v) in params) add(k, v)
        }.build()
        val req = Request.Builder()
            .url("https://oauth.vk.com/token")
            .post(form)
            .header("User-Agent", userAgentProvider.userAgent())
            .header("X-VK-Android-Client", "new")
            .header("X-Get-Processing-Time", "1")
            .header("Accept", "application/json")
            .build()

        try {
            authOkHttpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string()
                if (body.isNullOrBlank()) {
                    appLogger.w(TAG, "login: empty body http=${resp.code}")
                    if (resp.code == 429) {
                        return@withContext LoginOutcome.NeedBrowserAuth(
                            BROWSER_AUTHORIZE_URL,
                            "VK ограничил прямой вход по паролю (HTTP 429). Войди через VK ID."
                        )
                    }
                    return@withContext LoginOutcome.IoFailure("empty response (http ${resp.code})")
                }
                parseResponse(body, resp.code)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            appLogger.w(TAG, "login: timeout", e)
            LoginOutcome.IoFailure("Таймаут ответа от VK. Попробуй войти через VK ID или позже.")
        } catch (e: InterruptedIOException) {
            appLogger.w(TAG, "login: interrupted timeout", e)
            LoginOutcome.IoFailure("Таймаут ответа от VK. Попробуй войти через VK ID или позже.")
        } catch (e: Exception) {
            appLogger.w(TAG, "login: network failure", e)
            LoginOutcome.IoFailure(e.message ?: e.javaClass.simpleName)
        }
    }

    internal suspend fun parseResponse(body: String, httpCode: Int = 200): LoginOutcome {
        val json = try {
            gson.fromJson(body, JsonObject::class.java)
        } catch (e: Exception) {
            appLogger.w(TAG, "login: malformed JSON http=$httpCode", e)
            if (httpCode == 429) {
                return LoginOutcome.NeedBrowserAuth(
                    BROWSER_AUTHORIZE_URL,
                    "VK ограничил прямой вход по паролю (HTTP 429). Войди через VK ID."
                )
            }
            return LoginOutcome.IoFailure("VK ответил мусором")
        }

        // Success path
        val token = json.get("access_token")?.takeIf { !it.isJsonNull }?.asString
        if (!token.isNullOrBlank()) {
            val userId = json.get("user_id")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
            val expires = json.get("expires_in")?.takeIf { !it.isJsonNull }?.asLong ?: 86_400L
            val exchangeToken = json.get("exchange_token")?.takeIf { !it.isJsonNull }?.asString
                ?: json.get("webview_refresh_token")?.takeIf { !it.isJsonNull }?.asString
            val createdMs = System.currentTimeMillis()
            userSession.setTokens(
                accessToken = token,
                userId = SessionTokens.normalizeUserId(userId),
                createdAtMs = createdMs,
                exchangeToken = exchangeToken
            )
            appLogger.i(TAG, "login: success userId=$userId expires=${expires}s exchange=${exchangeToken?.length ?: 0}")
            return LoginOutcome.Success(token, userId, expires)
        }

        val error = json.get("error")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val description = json.get("error_description")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val errType = json.get("error_type")?.takeIf { !it.isJsonNull }?.asString.orEmpty()

        when (error) {
            "need_validation" -> {
                val validationSid = json.get("validation_sid")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                val phoneMask = json.get("phone_mask")?.takeIf { !it.isJsonNull }?.asString
                val validationType = json.get("validation_type")?.takeIf { !it.isJsonNull }?.asString
                val redirectUri = json.get("redirect_uri")?.takeIf { !it.isJsonNull }?.asString
                appLogger.i(TAG, "login: need 2FA type=$validationType hasRedirect=${!redirectUri.isNullOrBlank()}")
                val codeFlow = validationType.equals("2fa_sms", ignoreCase = true) ||
                    validationType.equals("2fa_app", ignoreCase = true)
                if (!redirectUri.isNullOrBlank() && (!codeFlow || validationSid.isBlank())) {
                    return LoginOutcome.NeedBrowserAuth(
                        redirectUri = redirectUri,
                        message = "VK требует подтверждения входа через VK ID."
                    )
                }
                return LoginOutcome.NeedSms(validationSid, phoneMask, validationType, redirectUri)
            }
            "need_captcha" -> {
                val sid = json.get("captcha_sid")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                val img = json.get("captcha_img")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                appLogger.i(TAG, "login: need captcha sid=…${sid.takeLast(4)}")
                return LoginOutcome.NeedCaptcha(sid, img)
            }
            "invalid_request", "invalid_client" -> {
                if (LoginErrorRules.isRateLimitedError(httpCode, error, errType, description)) {
                    return LoginOutcome.NeedBrowserAuth(
                        redirectUri = BROWSER_AUTHORIZE_URL,
                        message = description.ifBlank {
                            "VK ограничил прямой вход по паролю (частые попытки). Войди через VK ID."
                        }
                    )
                }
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
                appLogger.w(TAG, "login: unknown error=$error desc=$description")
                if (LoginErrorRules.isRateLimitedError(httpCode, error, errType, description)) {
                    return LoginOutcome.NeedBrowserAuth(
                        redirectUri = BROWSER_AUTHORIZE_URL,
                        message = description.ifBlank {
                            "VK ограничил прямой вход по паролю (частые попытки). Войди через VK ID."
                        }
                    )
                }
                return LoginOutcome.Blocked(description.ifBlank { "Ошибка VK: $error" })
            }
        }
    }

    companion object {
        private const val TAG = "VkAuthLogin"
        private const val AUTH_CALL_TIMEOUT_SEC = 25L

        private const val VK_CLIENT_ID = "2274003"
        private const val VK_CLIENT_SECRET = "hHbZxrka2uZ6jB1inYsH"

        // Kate Mobile OAuth implicit authorize URL — works with VK ID (id.vk.com)
        // when direct grant_type=password on oauth.vk.com/token is throttled or blocked.
        const val BROWSER_AUTHORIZE_URL =
            "https://oauth.vk.com/authorize?client_id=2685278&display=mobile&redirect_uri=https://oauth.vk.com/blank.html&scope=audio,offline,friends&response_type=token&v=5.131"

        internal fun normalizeLoginInput(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.contains('@')) return trimmed
            val compact = buildString {
                for (ch in trimmed) {
                    if (ch == ' ' || ch == '-' || ch == '(' || ch == ')') continue
                    append(ch)
                }
            }
            val digitsOnly = compact.removePrefix("+")
            return if (digitsOnly.length in 7..15 && digitsOnly.all { it.isDigit() }) compact else trimmed
        }
    }
}
