package com.katplus.app.data.session

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

data class ParsedTokenInput(
    val accessToken: String,
    val userId: String? = null,
    val exchangeToken: String? = null
)

/**
 * Normalizes manual token pastes and captured WebView OAuth redirects:
 * raw tokens, quoted tokens, `Bearer <token>`, or VK OAuth redirect URLs
 * (`oauth.vk.com/blank.html#access_token=...&user_id=...`).
 * Pure Kotlin so it is directly covered by JVM unit tests.
 */
object TokenInputParser {
    fun parse(rawInput: String?): ParsedTokenInput {
        var s = rawInput.orEmpty().trim()
        if (s.isEmpty()) return ParsedTokenInput("")

        if ((s.startsWith("\"") && s.endsWith("\"") && s.length >= 2) ||
            (s.startsWith("'") && s.endsWith("'") && s.length >= 2)
        ) {
            s = s.substring(1, s.length - 1).trim()
        }
        if (s.startsWith("Bearer ", ignoreCase = true)) {
            s = s.substring(7).trim()
        }

        val paramsSection = when {
            s.contains("access_token=", ignoreCase = true) -> {
                val hashIdx = s.indexOf('#')
                val queryIdx = s.indexOf('?')
                when {
                    hashIdx >= 0 && s.indexOf("access_token=", hashIdx, ignoreCase = true) >= 0 ->
                        s.substring(hashIdx + 1)
                    queryIdx >= 0 && s.indexOf("access_token=", queryIdx, ignoreCase = true) >= 0 -> {
                        val afterQuery = s.substring(queryIdx + 1)
                        val frag = afterQuery.indexOf('#')
                        if (frag >= 0) afterQuery.substring(0, frag) else afterQuery
                    }
                    else -> s
                }
            }
            else -> null
        }

        if (paramsSection != null) {
            var token = ""
            var userId: String? = null
            var exchangeToken: String? = null
            for (pair in paramsSection.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = decode(pair.substring(0, eq)).trim()
                val value = decode(pair.substring(eq + 1)).trim()
                when (key) {
                    "access_token" -> token = value
                    "user_id" -> userId = SessionTokens.normalizeUserId(value)
                    "exchange_token", "webview_refresh_token" ->
                        if (value.isNotBlank()) exchangeToken = value
                }
            }
            return ParsedTokenInput(
                accessToken = token,
                userId = userId,
                exchangeToken = exchangeToken
            )
        }

        return ParsedTokenInput(accessToken = s.trim(), userId = null, exchangeToken = null)
    }

    private fun decode(part: String): String = try {
        URLDecoder.decode(part, StandardCharsets.UTF_8.name())
    } catch (_: Exception) {
        part
    }
}
