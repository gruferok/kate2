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
}
