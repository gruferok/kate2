package com.katplus.app.data.session

import com.google.gson.Gson
import com.google.gson.JsonArray

data class LegacySessionPrefsSnapshot(
    val accessToken: String,
    val userId: String?,
    val createdMs: Long,
    val exchangeToken: String?
)

data class OfficialVkPrefsSnapshot(
    val accessToken: String,
    val userId: Long,
    val createdMs: Long
)

/**
 * Pure Kotlin parser for SharedPreferences XML files read from legacy EMO/KatPlus
 * installs (`user_session.xml`, `vk_device_id.xml`) or the official VK app
 * (`single_file_pref.xml`).
 */
object LegacyPrefsParser {
    private val STRING_TAG_REGEX = Regex(
        """<string\s+name="([^"]+)">([\s\S]*?)</string>"""
    )
    private val LONG_TAG_REGEX = Regex(
        """<long\s+name="([^"]+)"\s+value="(-?\d+)"\s*/>"""
    )
    private val OFFICIAL_SESSION_REGEX = Regex(
        """session_management_unencrypted__authorized">\s*([^<]+)</string>"""
    )

    fun parseSessionPrefsXml(xml: String?): LegacySessionPrefsSnapshot? {
        if (xml.isNullOrBlank()) return null
        val strings = extractStrings(xml)
        val rawToken = strings["vk_access_token"]?.trim().orEmpty()
        if (rawToken.isEmpty()) return null
        val userId = SessionTokens.normalizeUserId(strings["vk_user_id"])
        val exchange = strings["vk_exchange_token"]?.trim()?.takeIf { it.isNotEmpty() }
        val createdMs = extractLongs(xml)["vk_token_created_at"]?.takeIf { it > 0L } ?: 0L
        return LegacySessionPrefsSnapshot(
            accessToken = rawToken,
            userId = userId,
            createdMs = createdMs,
            exchangeToken = exchange
        )
    }

    fun parseDeviceIdXml(xml: String?): String? {
        if (xml.isNullOrBlank()) return null
        return extractStrings(xml)["device_id"]?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun parseOfficialVkPrefsXml(xml: String?): OfficialVkPrefsSnapshot? {
        if (xml.isNullOrBlank()) return null
        val match = OFFICIAL_SESSION_REGEX.find(xml) ?: return null
        val rawJson = unescapeXml(match.groupValues[1]).trim()
        return try {
            val arr = Gson().fromJson(rawJson, JsonArray::class.java) ?: return null
            if (arr.size() == 0) return null
            val first = arr[0].asJsonObject
            val tokenObj = first.getAsJsonObject("token") ?: return null
            val token = tokenObj["value"]?.asString?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val createdMs = tokenObj["createdMs"]?.asLong ?: 0L
            val userId = first.getAsJsonObject("userData")?.get("userId")?.asLong ?: 0L
            OfficialVkPrefsSnapshot(accessToken = token, userId = userId, createdMs = createdMs)
        } catch (_: Exception) {
            null
        }
    }

    private fun extractStrings(xml: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (m in STRING_TAG_REGEX.findAll(xml)) {
            out[m.groupValues[1]] = unescapeXml(m.groupValues[2])
        }
        return out
    }

    private fun extractLongs(xml: String): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        for (m in LONG_TAG_REGEX.findAll(xml)) {
            m.groupValues[2].toLongOrNull()?.let { out[m.groupValues[1]] = it }
        }
        return out
    }

    internal fun unescapeXml(raw: String): String = raw
        .replace("&quot;", "\"")
        .replace("&#10;", "\n")
        .replace("&#13;", "\r")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
}
