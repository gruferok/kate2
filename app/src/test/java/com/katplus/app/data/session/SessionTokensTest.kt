package com.katplus.app.data.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K-05 hotfix: `setTokens` must not wipe the stored exchange rotator when the
 * caller passes no (or a blank) one — that is a routine plain-token refresh.
 * The rotator dies only with `clear()`/logout or a login for another account.
 */
class SessionTokensTest {

    @Test
    fun accountChanged_detection() {
        assertTrue(SessionTokens.isAccountChanged("1", "2"))
        assertFalse(SessionTokens.isAccountChanged("1", "1"))
        // Unknown side is not a change — the refresh path passes ids through.
        assertFalse(SessionTokens.isAccountChanged(null, "2"))
        assertFalse(SessionTokens.isAccountChanged("1", null))
        assertFalse(SessionTokens.isAccountChanged(null, null))
        assertFalse(SessionTokens.isAccountChanged("1", ""))
    }

    @Test
    fun blankIncoming_keepsStoredRotator() {
        // THE regression: auth.refreshTokens returned only an access_token and
        // the old code wrote ""/null over vk_exchange_token.
        assertEquals("EX1", SessionTokens.resolveExchangeToken("EX1", null, accountChanged = false))
        assertEquals("EX1", SessionTokens.resolveExchangeToken("EX1", "", accountChanged = false))
        assertEquals("EX1", SessionTokens.resolveExchangeToken("EX1", "   ", accountChanged = false))
    }

    @Test
    fun nonBlankIncoming_wins() {
        assertEquals("EX2", SessionTokens.resolveExchangeToken("EX1", "EX2", accountChanged = false))
        assertEquals("EX2", SessionTokens.resolveExchangeToken("EX1", "EX2", accountChanged = true))
        assertEquals("EX2", SessionTokens.resolveExchangeToken(null, "EX2", accountChanged = false))
    }

    @Test
    fun accountChange_dropsStoredRotator_evenWhenIncomingIsBlank() {
        assertNull(SessionTokens.resolveExchangeToken("EX1", null, accountChanged = true))
        assertNull(SessionTokens.resolveExchangeToken("EX1", "", accountChanged = true))
    }

    @Test
    fun nothingStored_staysNull() {
        assertNull(SessionTokens.resolveExchangeToken(null, null, accountChanged = false))
    }

    /** F-A1/A2/A3 (review 1_V14): "0" is "unknown", never a real VK id. */
    @Test
    fun zeroUserId_isUnknown_notAnAccount() {
        // A pasted/rotated token whose response lacked user_id must not look
        // like an account switch on the next write with a real id.
        assertFalse(SessionTokens.isAccountChanged("0", "123"))
        assertFalse(SessionTokens.isAccountChanged("123", "0"))
        assertFalse(SessionTokens.isAccountChanged("0", "0"))
        assertFalse(SessionTokens.isAccountChanged("0", null))
        assertFalse(SessionTokens.isAccountChanged(null, "0"))
        // Real ids still compare normally around the sentinel.
        assertTrue(SessionTokens.isAccountChanged("1", "2"))
        // The rotator merge follows the same decision: no change → keep.
        assertEquals("EX1", SessionTokens.resolveExchangeToken("EX1", null,
            accountChanged = SessionTokens.isAccountChanged("0", "123")))
    }

    @Test
    fun normalizeUserId_neverPersistsZero() {
        // Long form: the write sites (login response, root-prefs snapshot).
        assertNull(SessionTokens.normalizeUserId(0L))
        assertNull(SessionTokens.normalizeUserId(-1L))
        assertEquals("123", SessionTokens.normalizeUserId(123L))
        // String form: legacy/pre-existing values.
        assertNull(SessionTokens.normalizeUserId(null))
        assertNull(SessionTokens.normalizeUserId(""))
        assertNull(SessionTokens.normalizeUserId("   "))
        assertNull(SessionTokens.normalizeUserId("0"))
        assertEquals("123", SessionTokens.normalizeUserId("  123  "))
    }

    @Test
    fun replaceSession_dropsPreviousRotator_evenWhenSameAccountAndBlankIncoming() {
        assertNull(
            SessionTokens.resolveExchangeToken(
                storedExchange = "EX1",
                incoming = null,
                accountChanged = false,
                replaceSession = true
            )
        )
        assertEquals(
            "EX2",
            SessionTokens.resolveExchangeToken(
                storedExchange = "EX1",
                incoming = "EX2",
                accountChanged = false,
                replaceSession = true
            )
        )
    }

    /**
     * The desktop's VkAuthClient.ParseResponse now follows exactly this
     * decision table (pinned in VkAuthLoginParseTests.cs on the C# side):
     * an unknown/blank id on either side is NOT a change of account, and the
     * rotator merge has the three branches below. Both platforms must stay in
     * lockstep — a divergence here is the K-05 class of bug.
     */
    @Test
    fun desktop_mirror_decision_table() {
        assertFalse(SessionTokens.isAccountChanged("   ", "5"))
        assertFalse(SessionTokens.isAccountChanged("5", "   "))
        assertFalse(SessionTokens.isAccountChanged("5", "5"))
        assertTrue(SessionTokens.isAccountChanged("5", "7"))

        assertEquals("ex1", SessionTokens.resolveExchangeToken("ex1", "", accountChanged = false))
        assertEquals("ex1", SessionTokens.resolveExchangeToken("ex1", null, accountChanged = false))
        assertEquals("ex2", SessionTokens.resolveExchangeToken("ex1", "ex2", accountChanged = false))
        assertEquals("ex2", SessionTokens.resolveExchangeToken("ex1", "ex2", accountChanged = true))
        assertNull(SessionTokens.resolveExchangeToken("ex1", "", accountChanged = true))
        assertNull(SessionTokens.resolveExchangeToken(null, null, accountChanged = false))
    }
}
