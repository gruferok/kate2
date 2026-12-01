package com.katplus.app.data.session

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class UserSession @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val prefs: SharedPreferences = context.getSharedPreferences("user_session", Context.MODE_PRIVATE)

    fun getToken(): String? = synchronized(this) {
        prefs.getString("vk_access_token", null)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun getUserId(): String? = synchronized(this) {
        SessionTokens.normalizeUserId(prefs.getString("vk_user_id", null))
    }

    /**
     * Observable mirror of the VK user id. Lets UI that depends on "is this my
     * playlist" recompute when login / token-refresh changes the id, instead of
     * reading a one-shot snapshot that never updates while a screen is open.
     */
    private val _userIdFlow = MutableStateFlow(getUserId())
    val userIdFlow: StateFlow<String?> = _userIdFlow.asStateFlow()

    private val _authRequired = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val authRequired: SharedFlow<Unit> = _authRequired.asSharedFlow()

    private var lastAuthRequiredToken: String? = null

    fun notifyAuthRequired(deadToken: String?) {
        val key = deadToken?.trim().orEmpty()
        val emit = synchronized(this) {
            val current = getToken().orEmpty()
            when {
                current.isNotEmpty() && key.isNotEmpty() && current != key -> false
                key.isNotEmpty() && lastAuthRequiredToken == key -> false
                else -> {
                    lastAuthRequiredToken = key
                    true
                }
            }
        }
        if (emit) _authRequired.tryEmit(Unit)
    }

    fun getTokenCreatedAt(): Long = synchronized(this) {
        prefs.getLong("vk_token_created_at", 0L)
    }

    /**
     * The `exchange_token` (or `webview_refresh_token`, depending on which
     * grant flow VK used) is what the official app feeds into
     * `auth.refreshTokens`. Captured during initial login if VK includes it
     * in the OAuth response, then rotated on every successful refresh.
     * Absence is fine — we fall through to the legacy FCM-receipt path.
     */
    fun getExchangeToken(): String? = synchronized(this) {
        prefs.getString("vk_exchange_token", null)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Token is considered stale once older than [maxAgeMs] — refresh proactively.
     * An unknown timestamp (`createdAt == 0L`) means we never recorded when
     * this token was issued, so the safe default is to treat it as stale and
     * trigger a refresh on the next call.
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
        exchangeToken: String? = null,
        replaceSession: Boolean = false
    ) {
        val cleanToken = accessToken?.trim()?.takeIf { it.isNotEmpty() }
        val cleanUserId = SessionTokens.normalizeUserId(userId)
        synchronized(this) {
            val storedUserId = prefs.getString("vk_user_id", null)
            val accountChanged = SessionTokens.isAccountChanged(storedUserId, cleanUserId)
            val resolvedExchange = SessionTokens.resolveExchangeToken(
                storedExchange = prefs.getString("vk_exchange_token", null),
                incoming = exchangeToken,
                accountChanged = accountChanged,
                replaceSession = replaceSession
            )
            // Keep existing userId if incoming userId is unknown and not replacing session.
            val finalUserId = if (cleanUserId != null || replaceSession || accountChanged) {
                cleanUserId
            } else {
                SessionTokens.normalizeUserId(storedUserId)
            }

            prefs.edit().apply {
                if (cleanToken != null) putString("vk_access_token", cleanToken)
                else remove("vk_access_token")
                if (finalUserId != null) putString("vk_user_id", finalUserId)
                else remove("vk_user_id")
                putLong("vk_token_created_at", createdAtMs)
                if (resolvedExchange != null) {
                    putString("vk_exchange_token", resolvedExchange)
                } else {
                    remove("vk_exchange_token")
                }
                apply()
            }
            lastAuthRequiredToken = null
            _userIdFlow.value = finalUserId
        }
    }

    fun updateUserIdIfTokenMatches(expectedToken: String, userId: String) {
        val cleanExpected = expectedToken.trim()
        val cleanUserId = SessionTokens.normalizeUserId(userId) ?: return
        if (cleanExpected.isEmpty()) return
        synchronized(this) {
            if (getToken() != cleanExpected) return
            val stored = SessionTokens.normalizeUserId(prefs.getString("vk_user_id", null))
            if (stored == cleanUserId) return
            prefs.edit().putString("vk_user_id", cleanUserId).apply()
            _userIdFlow.value = cleanUserId
        }
    }

    fun clear() {
        synchronized(this) {
            prefs.edit().clear().apply()
            lastAuthRequiredToken = null
            _userIdFlow.value = null
        }
    }
}
