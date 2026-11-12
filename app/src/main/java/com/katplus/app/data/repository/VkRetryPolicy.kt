package com.katplus.app.data.repository

/**
 * K-20 / K-19: which VK API failures may be retried.
 *
 * Two rules, both from the review record:
 *  1. Business / fatal VK errors (auth 5, captcha 14, access denied 15,
 *     invalid params 100, …) are NEVER retried — a retry cannot fix them and
 *     a non-idempotent method would just execute twice.
 *  2. Only transient transport failures are retried, and even those only for
 *     IDEMPOTENT methods: `audio.get` can run three times, `audio.add` must
 *     not — a SocketTimeout means the server MAY have already executed it.
 *     UnknownHost is the exception: DNS failed, so the request never left
 *     the device and any method is safe to re-send.
 *
 * Pure Kotlin so the classification is unit-testable on the JVM.
 */
object VkRetryPolicy {

    /**
     * VK error codes that indicate the request can never succeed on retry.
     * 5 = auth (token), 14 = captcha, 15 = access denied, 100 = bad params,
     * 6/9/17/29 = rate limits are handled by the 429/5xx path instead.
     */
    private val FATAL_CODES = setOf(5, 14, 15, 100)

    /** True for read-only methods whose repetition has no side effects. */
    fun isIdempotent(method: String): Boolean {
        val m = method.substringAfterLast('.')
        return when {
            m.startsWith("get") -> true
            m.startsWith("search") -> true
            m in setOf("getById", "getCatalog", "getSection", "getRecommendations") -> true
            else -> false
        }
    }

    /** VK-level error codes that must never be retried (K-19/K-20). */
    fun isFatalVkCode(code: Int): Boolean = code in FATAL_CODES

    /**
     * Whether a failed attempt may be re-sent.
     *
     * @param e the exception the attempt threw (VkApiError or a transport error).
     * @param attempt 1-based number of the attempt that just failed.
     * @param maxAttempts retry budget; `attempt >= maxAttempts` always stops.
     */
    fun shouldRetry(method: String, e: Exception, attempt: Int, maxAttempts: Int): Boolean {
        if (attempt >= maxAttempts) return false
        return when (e) {
            // Any VkApiError (Captcha/TokenInvalid/Other) is business-level:
            // the server processed the request and said no. Never retry.
            is VkApiError -> false
            // DNS failure: the request was never transmitted — safe for every
            // method, including non-idempotent ones.
            is java.net.UnknownHostException -> true
            // Timeout / IO: the request MAY have reached VK. Only re-send when
            // repeating it is harmless (K-20: no blind retry x3 on mutations).
            else -> isIdempotent(method)
        }
    }
}
