package dev.pocketlinux

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class PocketLinuxApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SESSION,
                getString(R.string.channel_session_name),
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    companion object {
        const val CHANNEL_SESSION = "session"
    }
}
