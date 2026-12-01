package com.katplus.app.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K-04: request assembly and `sig` computation. The expected MD5 values were
 * computed independently (python hashlib over the exact signed string) and
 * match the desktop reference `desktop/src/Emo.Core/Vk/VkSigner.cs`:
 * md5("/method/<m>?<k=v sorted by key><secret>") over RAW values.
 */
class VkApiRequestTest {

    private val secret = "hHbZxrka2uZ6jB1inYsH"

    @Test
    fun endpoint_hasNoQueryString() {
        val url = VkApiRequest.endpoint("https://api.vk.com/method/", "audio.search")
        assertEquals("https://api.vk.com/method/audio.search", url)
        assertFalse(url.contains("?"))
        assertFalse(url.contains("access_token"))
    }

    @Test
    fun signParams_matchesReferenceVector() {
        // sorted: access_token, client_id, device_id, https, lang, v
        val sig = VkApiRequest.signParams(
            "users.get",
            mapOf(
                "access_token" to "tok123",
                "v" to "5.131",
                "lang" to "ru",
                "https" to "1",
                "device_id" to "dev1",
                "client_id" to "2274003"
            ),
            secret
        )
        assertEquals("9e0e9c28bf520d576898560fcb94b530", sig)
    }

    @Test
    fun signParams_usesRawUnencodedValues() {
        // A value with a space and Cyrillic must be hashed as-is; URL-encoding
        // it would produce a different digest than the VK server derives.
        val sig = VkApiRequest.signParams(
            "audio.search",
            mapOf(
                "q" to "Моя песня круг",
                "count" to "5",
                "access_token" to "tok123",
                "v" to "5.131",
                "lang" to "ru",
                "https" to "1",
                "device_id" to "dev1",
                "client_id" to "2274003"
            ),
            secret
        )
        assertEquals("e0874b81215cc012d306a5bc1d13a4c2", sig)
    }

    @Test
    fun formParams_signsBeforeSigJoins_andEverythingGoesToTheBody() {
        val pairs = VkApiRequest.formParams(
            method = "audio.get",
            params = mapOf("count" to "2"),
            token = "t",
            apiVersion = "5.131",
            deviceId = "d",
            clientId = "2274003",
            clientSecret = secret
        )
        val map = pairs.toMap()
        // sig over everything except sig itself.
        assertEquals("67e5c82d4615489f97a240cffde18c35", map["sig"])
        assertEquals("t", map["access_token"])
        assertEquals("5.131", map["v"])
        assertEquals("ru", map["lang"])
        assertEquals("1", map["https"])
        assertEquals("d", map["device_id"])
        assertEquals("2274003", map["client_id"])
        assertEquals("2", map["count"])
        // The body list is the ONLY transport: nothing may require a query
        // string, so every parameter (token and sig included) must be here.
        assertTrue(pairs.any { it.first == "access_token" })
        assertTrue(pairs.any { it.first == "sig" })
    }

    @Test
    fun formParams_callerSuppliedVersionWins() {
        val pairs = VkApiRequest.formParams(
            method = "catalog.get",
            params = mapOf("need_blocks" to "1", "v" to "5.199"),
            token = "t",
            apiVersion = "5.131",
            deviceId = "d",
            clientId = "2274003",
            clientSecret = secret
        )
        val map = pairs.toMap()
        assertEquals("5.199", map["v"])
    }

    @Test
    fun signParams_isOrderInsensitive() {
        val a = mapOf("b" to "2", "a" to "1", "c" to "3")
        val b = mapOf("c" to "3", "b" to "2", "a" to "1")
        assertEquals(
            VkApiRequest.signParams("m", a, secret),
            VkApiRequest.signParams("m", b, secret)
        )
    }

    @Test
    fun formParams_travelsInTheSignedSortedOrder() {
        // The FormBody must carry the keys in the SAME sorted order signParams
        // computed sig over — the body travels exactly as signed.
        val pairs = VkApiRequest.formParams(
            method = "audio.get",
            params = mapOf("count" to "2", "owner_id" to "-1", "offset" to "0"),
            token = "t",
            apiVersion = "5.131",
            deviceId = "d",
            clientId = "2274003",
            clientSecret = secret
        )
        val keys = pairs.map { it.first }
        assertEquals(keys.sorted(), keys)
        // Caller-supplied keys and the envelope alike all sit in one sorted run.
        assertEquals(
            listOf("access_token", "client_id", "count", "device_id", "https", "lang", "offset", "owner_id", "sig", "v"),
            keys
        )
    }
}
