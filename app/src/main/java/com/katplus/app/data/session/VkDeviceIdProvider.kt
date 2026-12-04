package com.katplus.app.data.session

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Computes the same `device_id` value the official VK Android app sends.
 *
 * Reverse-engineered from `xsna/urc0.java` (RealDeviceIdProvider) in
 * `com.vkontakte.android` 8.174.x: the value is derived from the OS-level
 * Android ID joined with an MD5 of the device's build fingerprint, separated
 * by `|`. The official app caches the result in shared prefs and reuses it
 * across launches.
 *
 * Why this matters for us: VK's OAuth backend cross-checks `device_id` between
 * `oauth.vk.com/token` (where login happens) and subsequent `api.vk.com`
 * calls. A constant fake like `fa3a5872c0c3a55d` is detected and the issued
 * token is silently invalidated — that was the most likely root cause of our
 * "token expired immediately after login" symptom.
 */
@Singleton
class VkDeviceIdProvider @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("vk_device_id", Context.MODE_PRIVATE)

    /** Returns the cached device_id or computes-and-caches one on first call. */
    fun get(): String {
        prefs.getString(KEY, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val fresh = compute()
        prefs.edit().putString(KEY, fresh).apply()
        return fresh
    }

    /**
     * Adopts a device_id saved by an earlier comit/legacy build before storing
     * its token so VK sees a consistent (token, device_id) binding.
     */
    fun adoptLegacyDeviceId(legacyDeviceId: String?) {
        val clean = legacyDeviceId?.trim().orEmpty()
        if (clean.isEmpty()) return
        prefs.edit().putString(KEY, clean).apply()
    }

    @SuppressLint("HardwareIds")
    private fun compute(): String {
        // ANDROID_ID is the per-device, per-user ID Google designed for ad
        // attribution; it survives reboots and changes only on factory reset.
        // Same primitive the official VK app reads.
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty().ifBlank { "0" }

        val buildFingerprint = listOf(
            Build.PRODUCT,
            Build.BOARD,
            Build.BRAND,
            Build.DEVICE,
            Build.MANUFACTURER,
            Build.MODEL,
            Build.HARDWARE,
            Build.TAGS
        ).joinToString("|") { it.orEmpty() }

        val md5 = MessageDigest.getInstance("MD5")
            .digest(buildFingerprint.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        return "$androidId|$md5"
    }

    private companion object {
        const val KEY = "device_id"
    }
}
