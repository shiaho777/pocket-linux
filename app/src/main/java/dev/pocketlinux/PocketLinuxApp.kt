package dev.pocketlinux

import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import dev.pocketlinux.core.Config
import dev.pocketlinux.service.LinuxSessionService
import java.io.File

private const val TAG = "PocketLinuxApp"

class PocketLinuxApp : Application() {

    @Volatile
    var foregroundActivityCount: Int = 0
        private set

    val isInForeground: Boolean get() = foregroundActivityCount > 0

    override fun onCreate() {
        super.onCreate()
        instance = this

        createNotificationChannels()
        initializeDirectories()
        registerForegroundTracker()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                Log.w(TAG, "Memory CRITICAL (level=$level) — clearing expendable caches")
                clearExpendableCaches()
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                Log.w(TAG, "Memory LOW (level=$level) — clearing download cache")
                clearDownloadCache()
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                Log.d(TAG, "Memory MODERATE (level=$level)")
            }
        }
    }

    private fun clearExpendableCaches() {
        clearDownloadCache()

        val tmpDir = Config.getTmpDir(this)
        tmpDir.listFiles()?.forEach { it.deleteRecursively() }

        val preserved = setOf(
            ".X11-unix", Config.VIRGL_SOCKET_NAME,
            "shm", "run", "pulse",
            "clipboard-x11-out", "pocketlinux-notification"
        )
        cacheDir.listFiles()?.forEach { file ->
            if (file.name !in preserved) {
                file.deleteRecursively()
            }
        }
    }

    private fun clearDownloadCache() {
        val downloadDir = Config.getDownloadsDir(this)
        downloadDir.listFiles()?.forEach { it.delete() }
    }

    private fun registerForegroundTracker() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                val previous = foregroundActivityCount
                foregroundActivityCount++

                if (previous == 0) notifyServiceForeground(true)
            }
            override fun onActivityStopped(activity: Activity) {
                foregroundActivityCount = (foregroundActivityCount - 1).coerceAtLeast(0)

                if (foregroundActivityCount == 0) notifyServiceForeground(false)
            }
            override fun onActivityCreated(a: Activity, s: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }

    private fun notifyServiceForeground(foreground: Boolean) {
        try {
            val intent = Intent(this, LinuxSessionService::class.java).apply {
                action = LinuxSessionService.ACTION_SET_FOREGROUND
                putExtra(LinuxSessionService.EXTRA_IS_FOREGROUND, foreground)
            }
            startService(intent)
            Log.d(TAG, "Foreground state → $foreground notified to service")
        } catch (e: Exception) {

            Log.d(TAG, "Service not active, foreground notification skipped")
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = getSystemService(NotificationManager::class.java)

            val sessionChannel = NotificationChannel(
                CHANNEL_SESSION,
                "Linux Session",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the Linux session running in background"
                setShowBadge(false)
            }

            val priorityChannel = NotificationChannel(
                CHANNEL_SESSION_PRIORITY,
                "Linux Session (Priority)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Elevated priority during memory pressure to protect session"
                setShowBadge(false)

                setSound(null, null)
                enableVibration(false)
            }

            val appNotifChannel = NotificationChannel(
                CHANNEL_APP,
                "Linux 应用通知",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Linux 桌面应用发出的通知（notify-send 等）"
                setShowBadge(true)
            }

            notificationManager.createNotificationChannels(
                listOf(sessionChannel, priorityChannel, appNotifChannel)
            )
        }
    }

    private fun initializeDirectories() {
        Config.getDistrosDir(this).mkdirs()
        Config.getDownloadsDir(this).mkdirs()
        Config.getBackupsDir(this).mkdirs()
        Config.getTmpDir(this).mkdirs()
    }

    companion object {
        lateinit var instance: PocketLinuxApp
            private set

        const val CHANNEL_SESSION = "session"
        const val CHANNEL_SESSION_PRIORITY = "session_priority"
        const val CHANNEL_APP = "app_notifications"
    }
}
