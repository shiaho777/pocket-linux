package dev.pocketlinux

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import dev.pocketlinux.core.Config

class PocketLinuxApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        
        createNotificationChannels()
        initializeDirectories()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = getSystemService(NotificationManager::class.java)

            // Session channel - for running Linux sessions
            val sessionChannel = NotificationChannel(
                CHANNEL_SESSION,
                "Linux Session",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the Linux session running in background"
                setShowBadge(false)
            }

            notificationManager.createNotificationChannel(sessionChannel)
        }
    }

    private fun initializeDirectories() {
        // Create necessary directories
        Config.getDistrosDir(this).mkdirs()
        Config.getDownloadsDir(this).mkdirs()
        Config.getBackupsDir(this).mkdirs()
        Config.getTmpDir(this).mkdirs()
    }

    companion object {
        lateinit var instance: PocketLinuxApp
            private set

        const val CHANNEL_SESSION = "session"
    }
}
