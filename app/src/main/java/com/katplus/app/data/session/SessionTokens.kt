package com.katplus.app.data.session

/**
 * Pure decision rules for what `UserSession.setTokens` may write into the
 * session store. Extracted so the K-05 regression is unit-testable on the JVM
 * (UserSession itself needs Android SharedPreferences).
 *
 * The rule set:
 *  - a NON-BLANK incoming `exchangeToken` always wins (auth.refreshTokens just
 *    rotated the rotator — the new one must be stored);
 *  - a null/blank incoming value must NEVER wipe a stored rotator: a plain
 *    token refresh that returns only an `access_token` is routine, and losing
 *    `vk_exchange_token` would silently demote every future refresh to the
 *    flaky FCM-receipt path until it fails with "user must re-auth";
 *  - the ONLY two ways to drop the stored rotator are an explicit `clear()`
 *    (logout) and a login/verify for a DIFFERENT `userId` — an old account's
 *    rotator must not be usable to mint tokens for another account.
 */
object SessionTokens {

    /**
     * True when the incoming token belongs to a different account than the one
     * currently stored. `null`/blank on either side is "unknown", not a change:
     * the refresh path legitimately passes the current id through.
     *
     * F-A3 (review 1_V14): "0" is ALSO "unknown", not a real VK id — every VK
     * user id starts at 1. Callers that fail to parse `user_id` from a login /
     * token response used to persist "0", and a later write with a real id then
     * looked like an account change: the stored rotator was wiped and
     * `resolveExchangeToken` dropped a freshly rotated one. The desktop treats
     * "0" as unknown (VkApiClient/TryStoreRefreshed) — this mirrors it.
     */
    fun isAccountChanged(storedUserId: String?, newUserId: String?): Boolean {
        val stored = normalizeUserId(storedUserId)
        val new = normalizeUserId(newUserId)
        return stored != null && new != null && stored != new
    }

    /** Sentinel some write paths produce when `user_id` is missing from a response. */
    const val UNKNOWN_USER_ID = "0"

    /**
     * The only form of a user id that may be persisted. `0`/negative = the
     * response carried no `user_id` → return null ("unknown"), never the
     * sentinel string. F-A1/F-A2 (review 1_V14): writing "0" made
     * [isAccountChanged] treat a later real id as an account switch and wipe
     * the rotator. VK ids start at 1, so `> 0` is exactly "parsed a real id".
     */
    fun normalizeUserId(userId: Long): String? =
        if (userId > 0) userId.toString() else null

    /** Same as [normalizeUserId] for callers holding the id as a string. */
    fun normalizeUserId(userId: String?): String? =
        userId?.trim()?.takeIf { it.isNotEmpty() && it != UNKNOWN_USER_ID }

    /**
     * What the exchange-token slot must hold after the write.
     *
     * @param storedExchange what the session currently holds (may be null).
     * @param incoming what this `setTokens` call carries (may be null/blank).
     * @param accountChanged see [isAccountChanged].
     * @return the value to persist; null means "remove the key".
     */
    fun resolveExchangeToken(storedExchange: String?, incoming: String?, accountChanged: Boolean): String? =
        resolveExchangeToken(storedExchange, incoming, accountChanged, replaceSession = false)

    fun resolveExchangeToken(
        storedExchange: String?,
        incoming: String?,
        accountChanged: Boolean,
        replaceSession: Boolean
    ): String? = when {
        // Fresh rotator from auth.refreshTokens — store it.
        !incoming.isNullOrBlank() -> incoming.trim()
        // Different account or explicit new manual/login session replacement:
        // the previous session's rotator must not survive.
        accountChanged || replaceSession -> null
        // Plain token refresh without a rotation: keep what we have.
        else -> storedExchange
    }
}
