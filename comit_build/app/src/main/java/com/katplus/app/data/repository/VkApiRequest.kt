package com.katplus.app.data.repository

import java.security.MessageDigest

/**
 * Pure assembly of one VK API request: the endpoint URL and the parameter list
 * that travels in the POST body. No Android, no OkHttp — unit-testable.
 *
 * K-04 / invariant 5: `access_token` and `sig` ride in a `FormBody`, never in
 * the URL query string. The request URL is exactly `base + method` with no
 * query part at all, so tokens cannot leak via logs, proxies or crash reports
 * that echo the URL.
 *
 * The signature itself is unchanged and must stay byte-identical to both the
 * old query-string implementation and the desktop client
 * (`desktop/src/Emo.Core/Vk/VkSigner.cs`):
 *
 *   sig = md5("/method/<method>?<k=v sorted by key, joined by &><client_secret>")
 *
 * computed over the RAW parameter values (no URL-encoding — the server
 * re-derives the signature from decoded parameters) and excluding `sig` itself
 * (call [signParams] before adding `sig` to the map, which [formParams] does).
 * The FormBody only changes the transport encoding of the wire copy, never the
 * bytes that get hashed.
 */
object VkApiRequest {

    /**
     * The clean request URL: `"<base><method>"`. Deliberately has no query
     * component — everything goes into the form body.
     */
    fun endpoint(baseUrl: String, method: String): String = "$baseUrl$method"

    /** MD5, lowercase hex — the primitive VK's `sig` is built from. */
    fun md5Hex(input: String): String =
        MessageDigest.getInstance("MD5").digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /**
     * `sig = md5("/method/<method>?<sorted k=v><secret>")` over raw values,
     * keys in ordinal (UTF-16 code unit) order — `toSortedMap` matches the
     * desktop `StringComparer.Ordinal` sort exactly.
     */
    fun signParams(method: String, params: Map<String, String>, clientSecret: String): String {
        val sorted = params.toSortedMap().entries.joinToString("&") { "${it.key}=${it.value}" }
        return md5Hex("/method/$method?$sorted$clientSecret")
    }

    /**
     * Full parameter list for the POST body: the caller's params plus the
     * standard envelope (token, api version, lang, https, device_id,
     * client_id) plus `sig` computed over everything except `sig` itself.
     *
     * Returned as ordered pairs ready for `FormBody.Builder.add(k, v)`, in the
     * SAME sorted key order the signature was computed over ([signParams]).
     * The wire order does not change the signed bytes (VK re-derives `sig`
     * from sorted decoded parameters), but keeping body order == signed order
     * removes any ambiguity about what was signed — and matches the desktop
     * client, which sends its form sorted too.
     */
    fun formParams(
        method: String,
        params: Map<String, String>,
        token: String?,
        apiVersion: String,
        deviceId: String,
        clientId: String,
        clientSecret: String,
        lang: String = "ru"
    ): List<Pair<String, String>> {
        val all = params.toMutableMap()
        token?.let { all["access_token"] = it }
        all["v"] = all["v"] ?: apiVersion
        all["lang"] = lang
        all["https"] = "1"
        all["device_id"] = deviceId
        all["client_id"] = clientId
        // sig is computed BEFORE it joins the map, exactly like the old code
        // (`mutableParams["sig"] = signParams(method, mutableParams)`).
        all["sig"] = signParams(method, all, clientSecret)
        // Sorted output: same key order as the signed string.
        return all.toSortedMap().entries.map { it.key to it.value }
    }
}
