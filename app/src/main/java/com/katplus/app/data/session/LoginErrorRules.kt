package com.katplus.app.data.session

/**
 * Pure classification of a VK OAuth `grant_type=password` error answer
 * (`invalid_request` / `invalid_client`). Extracted so the branch order is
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
        /** Anything else the grant rejected (locked out, banned, ...). */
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
}
