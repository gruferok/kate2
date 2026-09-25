package com.katplus.app.data.gdrive

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.vkontakte.music.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Surfaces a `notification` field from the remote config as a system notification.
 * Channel is created lazily on first emit so the Android settings panel won't
 * show an unused entry for users who never receive a remote message.
 */
@Singleton
class RemoteNotificationDispatcher @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val nm: NotificationManager? =
        context.getSystemService(NotificationManager::class.java)

    fun show(message: String) {
        val manager = nm ?: return
        ensureChannel(manager)

        val launchIntent = context.packageManager
            .getLaunchIntentForPackage(context.packageName)
            ?.apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP }
        val pi = launchIntent?.let {
            PendingIntent.getActivity(
                context, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .apply { if (pi != null) setContentIntent(pi) }
            .build()

        manager.notify(NOTIFICATION_ID, notif)
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Удалённые сообщения",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Сообщения, заданные в config.json на Google Drive"
        }
        manager.createNotificationChannel(channel)
    }

    private companion object {
        const val CHANNEL_ID = "emo_remote_messages"
        const val NOTIFICATION_ID = 9001
    }
}
