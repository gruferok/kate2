package com.katplus.app.data.session

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class UserSession @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val prefs: SharedPreferences = context.getSharedPreferences("user_session", Context.MODE_PRIVATE)

    fun getToken(): String? = prefs.getString("vk_access_token", null)

    fun getUserId(): String? = prefs.getString("vk_user_id", null)

    /**
     * Observable mirror of the VK user id. Lets UI that depends on "is this my
     * playlist" recompute when login / token-refresh changes the id, instead of
     * reading a one-shot snapshot that never updates while a screen is open.
     */
    private val _userIdFlow = MutableStateFlow(getUserId())
    val userIdFlow: StateFlow<String?> = _userIdFlow.asStateFlow()

    fun getTokenCreatedAt(): Long = prefs.getLong("vk_token_created_at", 0L)

    /**
     * The `exchange_token` (or `webview_refresh_token`, depending on which
     * grant flow VK used) is what the official app feeds into
     * `auth.refreshTokens`. Captured during initial login if VK includes it
     * in the OAuth response, then rotated on every successful refresh.
     * Absence is fine — we fall through to the legacy FCM-receipt path.
     */
    fun getExchangeToken(): String? = prefs.getString("vk_exchange_token", null)

    /**
     * Token is considered stale once older than [maxAgeMs] — refresh proactively.
     * An unknown timestamp (`createdAt == 0L`) means we never recorded when
     * this token was issued, so the safe default is to treat it as stale and
     * trigger a refresh on the next call. The previous behaviour (returning
     * false on 0L) hid the staleness and let dead tokens survive for hours.
     */
    fun isTokenStale(maxAgeMs: Long = 6 * 60 * 60 * 1000L): Boolean {
        val createdAt = getTokenCreatedAt()
        if (createdAt == 0L) return true
        return System.currentTimeMillis() - createdAt > maxAgeMs
    }

    fun setTokens(
        accessToken: String?,
        userId: String?,
        createdAtMs: Long = System.currentTimeMillis(),
        exchangeToken: String? = null
    ) {
        // K-05 / hotfix: the decision table lives in [SessionTokens] (pure,
        // unit-tested). Summary: a blank incoming exchange token must never
        // wipe the stored rotator — that demoted every later refresh to the
        // FCM-receipt path and ended in "user must re-auth" with a session
        // that was still alive. The rotator is dropped only by [clear] or
        // when the incoming token belongs to a DIFFERENT userId.
        val storedUserId = prefs.getString("vk_user_id", null)
        val accountChanged = SessionTokens.isAccountChanged(storedUserId, userId)
        val resolvedExchange = SessionTokens.resolveExchangeToken(
            storedExchange = prefs.getString("vk_exchange_token", null),
            incoming = exchangeToken,
            accountChanged = accountChanged
        )

        prefs.edit().apply {
            putString("vk_access_token", accessToken)
            putString("vk_user_id", userId)
            putLong("vk_token_created_at", createdAtMs)
            if (resolvedExchange != null) {
                putString("vk_exchange_token", resolvedExchange)
            } else {
                remove("vk_exchange_token")
            }
            apply()
        }
        _userIdFlow.value = userId
    }

    fun clear() {
        prefs.edit().clear().apply()
        _userIdFlow.value = null
    }
}
