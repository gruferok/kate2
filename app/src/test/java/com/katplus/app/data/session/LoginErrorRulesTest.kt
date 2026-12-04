package com.katplus.app.data.session

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * F-A4 (review 1_V14): a wrong 2FA code must be reported as a wrong CODE, not
 * as a bad password. VK answers `invalid_request` with error types like
 * `otp_format_is_incorrect` / `wrong_otp`, and the old single password test
 * (`contains("incorrect")`) swallowed them. The branch order below is the
 * desktop mirror (VkAuthClient.ParseResponse) — keep the two in lockstep.
 */
class LoginErrorRulesTest {

    @Test
    fun wrongOtpCode_isWrongCode_notWrongPassword() {
        assertEquals(
            LoginErrorRules.Kind.WRONG_CODE,
            LoginErrorRules.classifyInvalidRequest("otp_format_is_incorrect", "")
        )
        assertEquals(
            LoginErrorRules.Kind.WRONG_CODE,
            LoginErrorRules.classifyInvalidRequest("wrong_otp", "")
        )
        assertEquals(
            LoginErrorRules.Kind.WRONG_CODE,
            LoginErrorRules.classifyInvalidRequest("invalid_code", "incorrect")
        )
        // Case-insensitive, "code" substring too (e.g. "code_has_expired").
        assertEquals(
            LoginErrorRules.Kind.WRONG_CODE,
            LoginErrorRules.classifyInvalidRequest("CODE_EXPIRED", "")
        )
    }

    @Test
    fun wrongPassword_isWrongCredentials() {
        assertEquals(
            LoginErrorRules.Kind.WRONG_CREDENTIALS,
            LoginErrorRules.classifyInvalidRequest("password_is_incorrect", "")
        )
        assertEquals(
            LoginErrorRules.Kind.WRONG_CREDENTIALS,
            LoginErrorRules.classifyInvalidRequest("incorrect_password", "")
        )
        // Generic "incorrect" without a code hint = the password test.
        assertEquals(
            LoginErrorRules.Kind.WRONG_CREDENTIALS,
            LoginErrorRules.classifyInvalidRequest("incorrect_request", "")
        )
        // Description may carry the password hint while errType is empty.
        assertEquals(
            LoginErrorRules.Kind.WRONG_CREDENTIALS,
            LoginErrorRules.classifyInvalidRequest("", "user password is wrong")
        )
    }

    @Test
    fun anythingElse_isBlocked() {
        assertEquals(
            LoginErrorRules.Kind.BLOCKED,
            LoginErrorRules.classifyInvalidRequest("user_is_banned", "")
        )
        assertEquals(
            LoginErrorRules.Kind.BLOCKED,
            LoginErrorRules.classifyInvalidRequest("", "")
        )
    }

    /**
     * Regression shape of the ORIGINAL bug: the same input used to fall into
     * the password branch first because "incorrect" matched inside
     * "otp_format_is_incorrect". If someone reorders the branches in
     * LoginErrorRules, this fails.
     */
    @Test
    fun codeBranchWins_overIncorrectSubstring() {
        val errType = "otp_format_is_incorrect"
        assertEquals(LoginErrorRules.Kind.WRONG_CODE, LoginErrorRules.classifyInvalidRequest(errType, "password"))
    }

    @Test
    fun detects_rate_limit_and_timeout_responses() {
        org.junit.Assert.assertTrue(LoginErrorRules.isRateLimitedError(429, "", "", ""))
        org.junit.Assert.assertTrue(LoginErrorRules.isRateLimitedError(401, "too_many_requests", "", ""))
        org.junit.Assert.assertTrue(LoginErrorRules.isRateLimitedError(401, "invalid_client", "", "Слишком частые попытки, таймаут"))
        org.junit.Assert.assertFalse(LoginErrorRules.isRateLimitedError(401, "invalid_client", "username_or_password_is_incorrect", "Неправильный логин или пароль"))
    }
}
