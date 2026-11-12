package com.katplus.app.data.cache

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.ContentMetadata

/**
 * K-09c glue: map Media3 cache state for one key into the pure
 * [SpanValidator] model, plus the authoritative content length when the cache
 * metadata knows it (`ContentMetadata.KEY_CONTENT_LENGTH`).
 */
internal fun Cache.spanSnapshot(key: String): Pair<List<SpanValidator.Span>, Long?> {
    val spans = getCachedSpans(key).map {
        SpanValidator.Span(
            position = it.position,
            length = it.length,
            fileLength = it.file?.length() ?: -1L
        )
    }
    val known = runCatching {
        val len = ContentMetadata.getContentLength(getContentMetadata(key))
        if (len > 0L) len else null
    }.getOrNull()
    return spans to known
}
