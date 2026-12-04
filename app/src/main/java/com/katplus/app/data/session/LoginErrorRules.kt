package com.katplus.app.data.session

/**
 * Classification rules for VK `oauth.vk.com/token` error responses. The branch order is
 * JVM-unit-testable — the same decision table as the desktop's
 * `VkAuthClient.ParseResponse` and the two must stay in lockstep.
 *
 * F-A4 (review 1_V14): the code check MUST come first. A wrong 2FA code comes
 * back as e.g. `otp_format_is_incorrect` / `wrong_otp`, which the generic
 * "incorrect" test would misreport as a bad password ("Blocked" on Android,
 * "wrong password" on desktop) — and the user would keep retyping their
 * password instead of the code.
 */
object LoginErrorRules {

    enum class Kind {
        /** A wrong/expired 2FA (SMS / authenticator) code — the user should retype the CODE. */
        WRONG_CODE,
        /** A wrong phone/email + password pair. */
        WRONG_CREDENTIALS,
        /** Anything else the grant rejected (locked out, banned, rate-limited...). */
        BLOCKED
    }

    fun classifyInvalidRequest(errType: String, description: String): Kind = when {
        errType.contains("otp", ignoreCase = true) ||
            errType.contains("code", ignoreCase = true) -> Kind.WRONG_CODE
        errType.contains("password", ignoreCase = true) ||
            errType.contains("incorrect", ignoreCase = true) ||
            description.contains("password", ignoreCase = true) -> Kind.WRONG_CREDENTIALS
        else -> Kind.BLOCKED
    }

    fun isRateLimitedError(
        httpCode: Int,
        error: String,
        errType: String,
        description: String
    ): Boolean {
        if (httpCode == 429) return true
        val combined = "$error $errType $description"
        return error.equals("too_many_requests", ignoreCase = true) ||
            combined.contains("too many", ignoreCase = true) ||
            combined.contains("too often", ignoreCase = true) ||
            combined.contains("flood", ignoreCase = true) ||
            combined.contains("rate limit", ignoreCase = true) ||
            combined.contains("timeout", ignoreCase = true) ||
            combined.contains("таймаут", ignoreCase = true) ||
            combined.contains("частых", ignoreCase = true) ||
            combined.contains("слишком часто", ignoreCase = true) ||
            combined.contains("попробуйте позже", ignoreCase = true) ||
            combined.contains("лимит", ignoreCase = true)
    }
}
