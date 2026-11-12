package com.katplus.app.data.log

/**
 * K-13 / K-13b: secrets must never reach `app_log.txt`, the logcat mirror, or
 * the GDrive log/report uploads. Redaction runs at TWO ends:
 *  - `AppLogger.enqueue` redacts every line as it is written (the file itself
 *    stays clean), and
 *  - `UploadWorker.redact` re-redacts at send time, so rows written before
 *    this guard existed cannot leak on upload either (defense in depth).
 *
 * Covered shapes: the VK token form `vk1.a.*` anywhere, `name=value` /
 * `name: value` pairs for secret-bearing keys (query strings, form bodies,
 * headers, cookies), the JSON `"name": "value"` form, and `Bearer <token>`.
 * Key names match on word boundaries only, so diagnostics like `monkey=5` or
 * `design=x` are not collateral damage. Longer names are listed first so
 * `access_token` wins over `token`.
 *
 * Pure Kotlin on purpose: unit-tested on the JVM without Android.
 */
object LogRedactor {

    /** VK access tokens have a fixed shape; catch them wherever they appear. */
    private val VK_TOKEN = Regex("""vk1\.a\.[A-Za-z0-9_\-]+""")

    /**
     * `name=value` / `name: value` / `name="value"` for secret-bearing keys.
     * Word boundaries on BOTH sides of the name keep substrings of longer
     * identifiers (monkey, design) from matching.
     */
    private val KV_PAIR = Regex(
        """(?i)((?<![A-Za-z0-9_])(?:access_token|refresh_token|client_secret|client_id_secret|auth_key|authkey|api_key|apikey|password|passwd|cookie|secret|token|sig|key)(?![A-Za-z0-9_])\s*[=:]\s*["']?)([^&\s"'<>;,]+)"""
    )

    /** JSON form: `"access_token": "..."` — the shape API bodies log as. */
    private val JSON_PAIR = Regex(
        """(?i)("(?:access_token|refresh_token|client_secret|client_id_secret|auth_key|authkey|api_key|apikey|password|passwd|cookie|secret|token|sig|key)"\s*:\s*")([^"]*)(")"""
    )

    /** `Authorization: Bearer <token>` and friends. */
    private val BEARER = Regex("""(?i)(\bBearer\s+)([A-Za-z0-9\-._~+/]+=*)""")

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var r = VK_TOKEN.replace(text, "vk1.a.[REDACTED]")
        r = JSON_PAIR.replace(r, "$1[REDACTED]$3")
        r = KV_PAIR.replace(r, "$1[REDACTED]")
        r = BEARER.replace(r, "$1[REDACTED]")
        return r
    }
}
