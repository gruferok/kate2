package com.katplus.app.data.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Payload trimming must never cut a UTF-8 sequence in half (Этап 3: кириллица
 * и суррогатные пары на границе лимита).
 */
class LogPayloadsTest {

    private fun noReplacement(s: String) {
        assertFalse("cut produced U+FFFD mojibake: $s", s.contains('\uFFFD'))
    }

    @Test fun underLimitIsUnchanged() {
        val s = "обычный текст"
        assertEquals(s, LogPayloads.trimPayload(s, 1024))
    }

    @Test fun exactlyAtLimitIsUnchanged() {
        val s = "а".repeat(100) // 200 UTF-8 bytes
        assertEquals(s, LogPayloads.trimPayload(s, 200))
    }

    /** The cut lands in the middle of a 2-byte Cyrillic character. */
    @Test fun cutInMiddleOfCyrillicCharStepsToBoundary() {
        // "а" = 2 bytes. maxBytes odd ⇒ the raw offset splits a character.
        val s = "б".repeat(50) // 100 bytes
        val out = LogPayloads.trimPayload(s, 11)
        assertTrue(out.startsWith(LogPayloads.TRUNCATE_MARKER))
        val trimmed = out.removePrefix(LogPayloads.TRUNCATE_MARKER)
        noReplacement(trimmed)
        // 11-byte budget landing mid-char keeps at most 10 bytes of tail chars.
        assertTrue("got ${trimmed.toByteArray().size} bytes", trimmed.toByteArray().size <= 11)
        assertTrue(trimmed.isNotEmpty())
        assertTrue(trimmed.all { it == 'б' })
    }

    /** Cyrillic tail right at the limit: content must decode cleanly. */
    @Test fun cyrillicAtLimitBoundary() {
        val s = "x" + "в".repeat(50) // 1 + 100 bytes
        val out = LogPayloads.trimPayload(s, 11)
        val trimmed = out.removePrefix(LogPayloads.TRUNCATE_MARKER)
        noReplacement(trimmed)
        // The cut steps forward past the continuation byte of "в".
        assertTrue(trimmed.all { it == 'в' })
    }

    /** 4-byte emoji (surrogate pair in UTF-16) straddling the cut. */
    @Test fun surrogatePairAtCutIsKeptWhole() {
        val s = "🎵".repeat(10) // 40 bytes, each emoji = 4 bytes
        val out = LogPayloads.trimPayload(s, 7)
        val trimmed = out.removePrefix(LogPayloads.TRUNCATE_MARKER)
        noReplacement(trimmed)
        assertTrue(trimmed.isNotEmpty())
        assertTrue(trimmed.length % 2 == 0)
        // Whole emojis only — never half of a surrogate pair.
        assertEquals("🎵".repeat(trimmed.length / 2), trimmed)
    }

    /** Tail preservation: the newest lines survive, the head is dropped. */
    @Test fun keepsTailNotHead() {
        val s = "старое\n".repeat(20) + "НОВОЕ"
        val out = LogPayloads.trimPayload(s, 20)
        val trimmed = out.removePrefix(LogPayloads.TRUNCATE_MARKER)
        noReplacement(trimmed)
        assertTrue(trimmed.endsWith("НОВОЕ"))
    }

    @Test fun mixedAsciiAndCyrillicNeverMangles() {
        val s = buildString { repeat(50) { append("abc-яблоко-") } }
        for (limit in 1..40) {
            val out = LogPayloads.trimPayload(s, limit)
            val trimmed = out.removePrefix(LogPayloads.TRUNCATE_MARKER)
            noReplacement(trimmed)
        }
    }
}
