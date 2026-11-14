package com.katplus.app.data.session

class UserSession(var storedToken: String? = "old", var exchange: String? = null) {
    fun getToken() = storedToken
    fun getUserId(): String? = "5"
    fun getExchangeToken() = exchange
    fun getTokenCreatedAt(): Long = System.currentTimeMillis()
    fun setTokens(accessToken: String?, userId: String?, createdAtMs: Long = 0, exchangeToken: String? = null) {
        storedToken = accessToken
        if (!exchangeToken.isNullOrBlank()) exchange = exchangeToken
    }
}
data class TokenSnapshot(val accessToken: String, val userId: Long, val createdMs: Long)
class VkDeviceIdProvider { fun get() = "device" }
class VkUserAgentProvider { fun userAgent() = "test" }
