package com.katplus.app.data.storage

/**
 * Retry bookkeeping for the one-shot `.m4a` → `.mp3` library conversion (K-10).
 *
 * The conversion pass writes its done-flag only when `failed == 0`:
 *
 * ```
 * if (failed == 0) prefs.edit().putBoolean(KEY_MP3_CONVERT_DONE, true).apply()
 * ```
 *
 * Converted tracks fall out of the candidate query on the next launch (their path now
 * ends in `.mp3`), so the pass only re-tries the stragglers — which sounds right until
 * a track fails for a *permanent* reason: a corrupt source container, a source the
 * decoder rejects, a device where `Mp3Encoder.isAvailable()` flips. Such a track never
 * converts, the flag is therefore never set, and every cold start re-attempts a full
 * decode + encode of every failing file, forever, while `_mp3ConversionStatus` pushes
 * "Конвертация в MP3: 1/1" into the UI each time. That is unbounded work on the main
 * startup path for a result that will not change.
 *
 * The fix keeps retries (a failure can be transient: the file was being written by a
 * concurrent download, the phone was out of space) but bounds them — [MAX_ATTEMPTS]
 * launches per track — and lets the pass declare itself finished once the only
 * remaining failures are ones that have exhausted their attempts. A track that
 * succeeds later simply stops being a candidate.
 *
 * Pure Kotlin, no Android types: unit-tested on the JVM (Mp3RetryTest) and in CI.
 */
object Mp3Retry {

    /** Launches a track may fail before it stops being retried. */
    const val MAX_ATTEMPTS = 3

    /** Whether this track should be attempted on the current pass. */
    fun shouldAttempt(trackId: String, failures: Map<String, Int>): Boolean =
        (failures[trackId] ?: 0) < MAX_ATTEMPTS

    /** Increments the counter for every id that failed this pass. */
    fun recordFailures(failures: Map<String, Int>, failedIds: Collection<String>): Map<String, Int> {
        if (failedIds.isEmpty()) return failures
        val out = HashMap<String, Int>(failures.size + failedIds.size)
        out.putAll(failures)
        for (id in failedIds) out[id] = (out[id] ?: 0) + 1
        return out
    }

    /** Drops ids that are no longer failing (converted, deleted, un-cached). */
    fun forgetSucceeded(failures: Map<String, Int>, succeededIds: Collection<String>): Map<String, Int> {
        if (succeededIds.isEmpty() || failures.isEmpty()) return failures
        return failures.filterKeys { it !in succeededIds }
    }

    /**
     * True when the pass may claim to be done: nothing failed at all, or every id that
     * did fail has exhausted [MAX_ATTEMPTS]. Without this the flag is only ever written
     * on a perfect pass, which for a permanently broken file never happens.
     */
    fun canClaimDone(failedIds: Collection<String>, failures: Map<String, Int>): Boolean =
        failedIds.all { !shouldAttempt(it, failures) }

    /** `id=count` lines; ids are never `=`-free by construction but are escaped anyway. */
    fun encode(failures: Map<String, Int>): String =
        failures.entries
            .filter { it.value > 0 }
            .sortedBy { it.key }
            .joinToString("\n") { "${it.key.replace("=", "\\=")}=${it.value}" }

    fun decode(raw: String?): Map<String, Int> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = HashMap<String, Int>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val split = trimmed.lastIndexOf('=')
            if (split <= 0) continue
            val id = trimmed.substring(0, split).replace("\\=", "=")
            val count = trimmed.substring(split + 1).toIntOrNull() ?: continue
            if (count > 0) out[id] = count
        }
        return out
    }
}
