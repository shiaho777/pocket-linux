package dev.pocketlinux.core

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.pocketlinux.MainActivity
import dev.pocketlinux.PocketLinuxApp
import dev.pocketlinux.R

object DesktopSetupNotifier {
    const val NOTIFICATION_ID = 1002

    fun showProgress(
        context: Context,
        progress: Float,
        message: String,
        title: String = 正在安装桌面环境
    ) {
        val percent = (progress.coerceIn(0f, 1f) * 100).toInt()
        val summary = message
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: 安装进行中

        val notification = baseBuilder(context, PocketLinuxApp.CHANNEL_SETUP)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setProgress(100, percent, progress <= 0f)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()

        notificationManager(context).notify(NOTIFICATION_ID, notification)
    }

    fun showCompleted(context: Context, message: String = 桌面环境安装完成) {
        val notification = baseBuilder(context, PocketLinuxApp.CHANNEL_SETUP)
            .setContentTitle(桌面安装完成)
            .setContentText(message)
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()

        notificationManager(context).notify(NOTIFICATION_ID, notification)
    }

    fun showFailed(context: Context, message: String) {
        val summary = message.lineSequence().firstOrNull { it.isNotBlank() } ?: 安装失败
        val notification = baseBuilder(context, PocketLinuxApp.CHANNEL_SETUP)
            .setContentTitle(桌面安装失败)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message.take(400)))
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .build()

        notificationManager(context).notify(NOTIFICATION_ID, notification)
    }

    fun cancel(context: Context) {
        notificationManager(context).cancel(NOTIFICATION_ID)
    }

    private fun baseBuilder(context: Context, channel: String): NotificationCompat.Builder {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
    }

    private fun notificationManager(context: Context): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
}
