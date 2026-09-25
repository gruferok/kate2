package com.katplus.app.data.session

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds the same User-Agent string the official VK app emits, in the format
 * extracted from `xsna/iub.java#case 2`:
 *
 *   `VKAndroidApp/<vName>-<vCode> (Android <release>; SDK <sdk>; <abi>; <maker> <model>; <lang>; <wxh>)`
 *
 * The version segment is read from the locally-installed `com.vkontakte.android`
 * if it is present (so we travel in lockstep with whatever VK ships) and falls
 * back to a known-good build (8.174.1) on devices where VK isn't installed.
 *
 * Display dimensions are emitted **tall × short** — that's what the official
 * app does on portrait-locked devices, and a transposed pair was one of the
 * fingerprint mismatches our previous hard-coded UA had.
 */
@Singleton
class VkUserAgentProvider @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val cached: String by lazy { build() }

    fun userAgent(): String = cached

    private fun build(): String {
        val (versionName, versionCode) = vkVersionPair()
        val release = Build.VERSION.RELEASE
        val sdk = Build.VERSION.SDK_INT
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val maker = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val lang = Locale.getDefault().language.ifBlank { "en" }

        val display = Resources.getSystem().displayMetrics
        val tall = maxOf(display.widthPixels, display.heightPixels)
        val short = minOf(display.widthPixels, display.heightPixels)

        return "VKAndroidApp/$versionName-$versionCode " +
            "(Android $release; SDK $sdk; $abi; $maker $model; $lang; ${tall}x${short})"
    }

    private fun vkVersionPair(): Pair<String, Long> {
        return runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageInfo("com.vkontakte.android", 0)
            val name = info.versionName.orEmpty().ifBlank { FALLBACK_VERSION_NAME }
            val code: Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
            name to code
        }.getOrElse { _: Throwable ->
            FALLBACK_VERSION_NAME to FALLBACK_VERSION_CODE
        }
    }

    private companion object {
        // Frozen snapshot from the APK pulled in `reverse/vk_official/`. Used
        // only when the official VK app isn't installed on the device.
        const val FALLBACK_VERSION_NAME = "8.174.1"
        const val FALLBACK_VERSION_CODE = 51488L
    }
}
