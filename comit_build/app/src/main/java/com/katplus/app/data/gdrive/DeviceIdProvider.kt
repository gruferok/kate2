package com.katplus.app.data.gdrive

import android.content.Context
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Provides a stable, anonymous per-install identifier using ANDROID_ID.
 * No permission required. Value is stable across reboots and survives app updates
 * but resets on factory reset or OS-level data clear.
 */
@Singleton
class DeviceIdProvider @Inject constructor(
    @ApplicationContext private val context: Context
) {
    val deviceId: String by lazy {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() }
            ?: "unknown_device"
    }
}
