package com.katplus.app.data.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K-13: no credential shape may survive into `app_log.txt` / the shipped log.
 */
class LogRedactionTest {

    @Test
    fun `access_token in a query string is masked`() {
        val line = "GET https://api.vk.com/method/audio.get?access_token=abc123&v=5.199"
        val out = LogRedaction.redact(line)
        assertFalse(out.contains("abc123"))
        assertTrue(out.contains("access_token=[REDACTED]"))
        assertTrue("the rest of the URL must stay readable", out.contains("v=5.199"))
    }

    @Test
    fun `sig is masked too`() {
        val out = LogRedaction.redact("https://m.vk.com/audio?act=play&sig=9f8e7d6c5b&id=1_2")
        assertFalse(out.contains("9f8e7d6c5b"))
        assertTrue(out.contains("sig=[REDACTED]"))
        assertTrue(out.contains("id=1_2"))
    }

    @Test
    fun `refresh token and client secret are masked`() {
        val out = LogRedaction.redact(
            "refresh_token=rt-1&client_secret=cs-2&client_id=2274003"
        )
        assertFalse(out.contains("rt-1"))
        assertFalse(out.contains("cs-2"))
        assertTrue(out.contains("client_id=2274003"))
    }

    @Test
    fun `password in a form body is masked`() {
        val out = LogRedaction.redact("POST /login grant_type=password&username=+7900&password=hunter2")
        assertFalse(out.contains("hunter2"))
        assertTrue(out.contains("password=[REDACTED]"))
        assertTrue("username is not a credential", out.contains("username=+7900"))
    }

    @Test
    fun `json bodies are masked`() {
        val out = LogRedaction.redact("""{"access_token":"vk1.a.SECRETVALUE","user_id":42}""")
        assertFalse(out.contains("SECRETVALUE"))
        assertTrue(out.contains("\"access_token\":\"[REDACTED]\""))
        assertTrue(out.contains("\"user_id\":42"))
    }

    @Test
    fun `vk token shape is masked even without a param name`() {
        val token = "vk1.a." + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8S9t0"
        val out = LogRedaction.redact("token expired: $token")
        assertFalse(out.contains(token))
        assertTrue(out.contains("vk1.a.[REDACTED]"))
    }

    @Test
    fun `legacy 85 char hex token is masked`() {
        val hex = "0123456789abcdef".repeat(5) + "0123f"
        assertEquals(85, hex.length)
        val out = LogRedaction.redact("old token $hex used")
        assertFalse(out.contains(hex))
        assertTrue(out.contains(LogRedaction.MASK))
    }

    @Test
    fun `bearer header is masked`() {
        val out = LogRedaction.redact("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig")
        assertFalse(out.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(out.contains("Bearer [REDACTED]"))
    }

    @Test
    fun `cookie header is masked`() {
        val out = LogRedaction.redact("Cookie: remixsid=deadbeef; remixlang=0")
        assertFalse(out.contains("deadbeef"))
        assertTrue(out.startsWith("Cookie: [REDACTED]"))
    }

    @Test
    fun `benign parameters are untouched`() {
        val line = "audio.get owner_id=-2001 count=50 offset=0 expires_in=86400 error_code=5"
        assertEquals(line, LogRedaction.redact(line))
    }

    @Test
    fun `several secrets in one line are all masked`() {
        val out = LogRedaction.redact(
            "retry access_token=a1 with sig=b2 after refresh_token=c3 (Bearer d4eeeeeeee)"
        )
        assertEquals(-1, out.indexOf("a1 "))
        assertFalse(out.contains("b2"))
        assertFalse(out.contains("c3"))
        assertFalse(out.contains("d4eeeeeeee"))
    }

    @Test
    fun `redaction is idempotent`() {
        val once = LogRedaction.redact("access_token=abc&sig=def token vk1.a.AAAAAAAAAAAAAAAAAAAAAA")
        assertEquals(once, LogRedaction.redact(once))
    }

    @Test
    fun `empty input stays empty`() {
        assertEquals("", LogRedaction.redact(""))
    }

    @Test
    fun `error_description is masked and shortened`() {
        val raw = "Invalid request: access_token=SECRET was revoked\nplease retry " + "x".repeat(400)
        val out = LogRedaction.redactDescription(raw)
        assertFalse(out.contains("SECRET"))
        assertFalse("newlines must not survive into one log line", out.contains("\n"))
        assertTrue("keeps a short excerpt only", out.length <= 161)
    }

    @Test
    fun `short description is kept as is`() {
        assertEquals(
            "Username or password is incorrect",
            LogRedaction.redactDescription("Username or password is incorrect")
        )
    }
}
