package com.katplus.app.data.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K-13 / K-13b: secret redaction for the log write path (AppLogger) and the
 * GDrive upload path (UploadWorker.redact). Non-secret diagnostics must come
 * through untouched — over-redaction hides bugs.
 */
class LogRedactorTest {

    @Test
    fun vkTokenShapeIsRedactedAnywhere() {
        assertEquals(
            "token vk1.a.[REDACTED] seen",
            LogRedactor.redact("token vk1.a.AAA-BBB_123 seen")
        )
        // Even under a key name the pair regex would not catch.
        assertEquals(
            "oauth_access_token=vk1.a.[REDACTED]",
            LogRedactor.redact("oauth_access_token=vk1.a.AAA-BBB_123")
        )
    }

    @Test
    fun queryPairsAreRedacted() {
        assertEquals(
            "https://api.vk.com/method/x?access_token=[REDACTED]&sig=[REDACTED]&count=2",
            LogRedactor.redact("https://api.vk.com/method/x?access_token=secret1&sig=deadbeef&count=2")
        )
    }

    @Test
    fun formHeaderAndCookiePairsAreRedacted() {
        assertEquals("cookie: [REDACTED]; path=/", LogRedactor.redact("cookie: Session=abc123; path=/"))
        assertEquals("client_secret=[REDACTED]", LogRedactor.redact("client_secret=hHbZxrka2uZ6jB1inYsH"))
        assertEquals("refresh_token=[REDACTED]", LogRedactor.redact("refresh_token=1//0abc"))
        assertEquals("password=[REDACTED]", LogRedactor.redact("password=hunter2"))
        assertEquals("key=[REDACTED]", LogRedactor.redact("key=AIzaXyz"))
    }

    @Test
    fun jsonPairsAreRedacted() {
        assertEquals(
            "{\"access_token\": \"[REDACTED]\", \"user_id\": 5}",
            LogRedactor.redact("{\"access_token\": \"secret123\", \"user_id\": 5}")
        )
    }

    @Test
    fun bearerIsRedacted() {
        assertEquals(
            "Authorization: Bearer [REDACTED]",
            LogRedactor.redact("Authorization: Bearer AbCd123.xYz")
        )
    }

    @Test
    fun nonSecretsSurviveUntouched() {
        val line = "reconcileCacheWithDisk: monkey=5 design=ok q=Моя песня круг id=12_34 status=QUEUED"
        assertEquals(line, LogRedactor.redact(line))
    }

    @Test
    fun redactionIsIdempotent() {
        val once = LogRedactor.redact("access_token=vk1.a.AAA sig=abc cookie: z=1")
        assertEquals(once, LogRedactor.redact(once))
    }

    @Test
    fun emptyStringPassesThrough() {
        assertEquals("", LogRedactor.redact(""))
    }

    @Test
    fun stackTraceStyleLineIsRedacted() {
        val line = "java.io.IOException: Failed to connect to https://api.vk.com/method/audio.get?access_token=tok&sig=s1"
        val r = LogRedactor.redact(line)
        assertFalse(r.contains("tok&"))
        assertTrue(r.contains("access_token=[REDACTED]"))
        assertTrue(r.contains("sig=[REDACTED]"))
    }
}
