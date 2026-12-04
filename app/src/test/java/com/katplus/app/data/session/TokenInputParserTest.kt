package com.katplus.app.data.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TokenInputParserTest {
    @Test
    fun parse_raw_trimmed_and_bearer_and_quoted() {
        assertEquals("vk1.a.abc", TokenInputParser.parse("  vk1.a.abc \n").accessToken)
        assertEquals("vk1.a.abc", TokenInputParser.parse("Bearer vk1.a.abc").accessToken)
        assertEquals("vk1.a.abc", TokenInputParser.parse("bearer   vk1.a.abc").accessToken)
        assertEquals("vk1.a.abc", TokenInputParser.parse("\"vk1.a.abc\"").accessToken)
        assertEquals("", TokenInputParser.parse("   ").accessToken)
    }

    @Test
    fun parse_oauth_fragment_and_query_extracts_token_and_userId() {
        val frag = TokenInputParser.parse(
            "https://oauth.vk.com/blank.html#access_token=vk1.a.tok123&expires_in=86400&user_id=42001"
        )
        assertEquals("vk1.a.tok123", frag.accessToken)
        assertEquals("42001", frag.userId)

        val queryZero = TokenInputParser.parse(
            "https://oauth.vk.com/blank.html?access_token=vk1.a.tok456&user_id=0"
        )
        assertEquals("vk1.a.tok456", queryZero.accessToken)
        assertNull(queryZero.userId)
    }

    @Test
    fun parse_oauth_fragment_extracts_exchange_token_when_present() {
        val frag = TokenInputParser.parse(
            "https://oauth.vk.com/blank.html#access_token=vk1.a.tok789&user_id=101&webview_refresh_token=ex_web_1"
        )
        assertEquals("vk1.a.tok789", frag.accessToken)
        assertEquals("101", frag.userId)
        assertEquals("ex_web_1", frag.exchangeToken)
    }
}
