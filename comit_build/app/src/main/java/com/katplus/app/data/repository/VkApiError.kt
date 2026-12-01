package com.katplus.app.data.repository

sealed class VkApiError(message: String) : Exception(message) {
    /** VK error_code 14 — the request requires solving a CAPTCHA. */
    class Captcha(val captchaImg: String, val captchaSid: String) : VkApiError("CAPTCHA required")
    /** VK error_code 5 — access token is invalid or expired. */
    class TokenInvalid(message: String) : VkApiError(message)
    /** Any other VK API-level error. */
    class Other(val code: Int, message: String) : VkApiError(message)
}
