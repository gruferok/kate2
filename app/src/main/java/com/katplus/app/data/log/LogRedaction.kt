package com.katplus.app.data.log

/**
 * K-13 — the one place that knows what a secret looks like in a log line.
 *
 * Before this, redaction lived only in `UploadWorker.redact` and ran at *ship*
 * time, covering exactly two shapes (`vk1.a.<token>` and `access_token=`).
 * Everything else went to `app_log.txt` verbatim and then to Drive:
 * `sig=`, `refresh_token=`, `id_token=`, `client_secret=`, `password=`,
 * `Authorization: Bearer …`, `Cookie: remixsid=…`, and JSON bodies such as
 * `{"access_token":"…"}`. `VkAuthLoginClient` also logged VK's raw
 * `error_description`, which occasionally echoes request parameters back.
 *
 * The rule set below is applied in *two* places on purpose:
 *
 *  * [AppLogger] redacts every line it writes — so a call site that forgets
 *    cannot leak, and the on-disk file is already clean when the user shares it;
 *  * [UploadWorker.redact] still runs before uploading — the file may predate
 *    this fix, or be edited/pasted by the user.
 *
 * Deliberately android-free so the table can be unit-tested on a JVM.
 */
object LogRedaction {

    const val MASK = "[REDACTED]"

    /** Param names whose values are credentials, in query strings and form bodies. */
    private const val SECRET_NAMES =
        "access_token|refresh_token|id_token|exchange_token|webview_refresh_token|" +
            "client_secret|auth_token|session_token|remixsid|password|passwd|sig|signature"

    /** `?access_token=…`, `&sig=…`, `password=…` — value runs to the next separator. */
    private val QUERY_PARAM = Regex(
        """(?i)([?&;]|\b)($SECRET_NAMES)=([^&\s"'\\,;]+)"""
    )

    /** `"access_token":"…"` / `'sig': '…'` — bodies we dump while debugging. */
    private val JSON_FIELD = Regex(
        """(?i)(["']?(?:$SECRET_NAMES)["']?\s*[:=]\s*)(["']?)[^"',&;\s]*"""
    )

    /** `Authorization: Bearer <token>` — keep the scheme, mask the token. */
    private val BEARER = Regex("""(?i)\b(bearer\s+)[A-Za-z0-9._\-+/=]{8,}""")

    /** A whole `Cookie:` value (remixsid, remixsid_secure, …). */
    private val COOKIE = Regex("""(?i)\b(cookie\s*:\s*)[^\r\n]+""")

    /** VK's current token shape — `vk1.a.<base64url>`. */
    private val VK_TOKEN = Regex("""(?i)\bvk\d?\.[a-z0-9]\.[A-Za-z0-9_\-]{16,}""")

    /** Legacy 85-char hex VK tokens (no prefix to key off). */
    private val LEGACY_TOKEN = Regex("""\b[a-f0-9]{85}\b""")

    /**
     * Mask every credential shape we know about. Idempotent: masking an already
     * masked string changes nothing ([MASK] contains no secret material).
     */
    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        out = QUERY_PARAM.replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}=$MASK" }
        out = JSON_FIELD.replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}$MASK" }
        out = BEARER.replace(out) { m -> "${m.groupValues[1]}$MASK" }
        out = COOKIE.replace(out) { m -> "${m.groupValues[1]}$MASK" }
        out = VK_TOKEN.replace(out, "vk1.a.$MASK")
        out = LEGACY_TOKEN.replace(out, MASK)
        return out
    }

    /**
     * Server-supplied free text (`error_description`, `error_msg`). VK is known
     * to echo request parameters into these, so mask first and then keep only a
     * short excerpt — the excerpt is for diagnostics, not for forensics.
     */
    fun redactDescription(text: String, maxLength: Int = 160): String {
        val oneLine = redact(text).replace(Regex("""\s+"""), " ").trim()
        return if (oneLine.length <= maxLength) oneLine else oneLine.take(maxLength) + "…"
    }
}
