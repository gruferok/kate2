package com.katplus.app.data.log

/**
 * Payload shaping shared by the log-upload path (Этап 3, см. UploadWorker).
 *
 * [trimPayload] keeps the TAIL of a log buffer (the most recent lines) under a
 * byte budget and never cuts a UTF-8 sequence in half: before the fix the cut
 * happened at a raw byte offset, so a multi-byte character straddling the
 * limit decoded into U+FFFD garbage (and the same slicing on a UTF-16 view of
 * the data would split surrogate pairs). The cut point is stepped forward past
 * continuation bytes (0b10xxxxxx), so a character at the boundary is either
 * fully kept or fully dropped.
 */
object LogPayloads {
    const val TRUNCATE_MARKER = "\n--- truncated ---\n"

    /**
     * Returns [content] unchanged when it fits into [maxBytes] UTF-8 bytes;
     * otherwise the last [maxBytes]-or-less bytes decoded at a code-point
     * boundary, prefixed with [TRUNCATE_MARKER].
     */
    fun trimPayload(content: String, maxBytes: Int): String {
        require(maxBytes > 0) { "maxBytes must be positive" }
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return content
        // Keep the tail (most recent log lines); prepend truncation marker.
        var start = bytes.size - maxBytes
        // Land on a code-point start: skip UTF-8 continuation bytes.
        while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) start++
        return TRUNCATE_MARKER + String(bytes, start, bytes.size - start, Charsets.UTF_8)
    }
}
