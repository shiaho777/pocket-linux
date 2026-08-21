package dev.pocketlinux.core

import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.pocketlinux.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

private const val TAG = "NotificationBridgeManager"

class NotificationBridgeManager(private val context: Context) {

    private var pollingJob: Job? = null

    private val bridgeFile: File
        get() = File(context.cacheDir, "pocketlinux-notification")

    fun start(scope: CoroutineScope) {
        pollingJob?.cancel()
        pollingJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                checkAndForward()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        pollingJob?.cancel()
        pollingJob = null
    }

    private fun checkAndForward() {
        val file = bridgeFile
        if (!file.exists() || file.length() == 0L) return
        try {

            val lines = file.readLines()
            file.delete()
            lines.forEach { line ->
                if (line.isNotBlank()) parseAndNotify(line)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error reading notification bridge: ${e.message}")
        }
    }

    private fun parseAndNotify(line: String) {

        val parts = line.split('\t', limit = 3)
        if (parts.isEmpty()) return
        val urgency  = parts.getOrNull(0) ?: "normal"
        val summary  = parts.getOrNull(1)?.trim() ?: return
        val body     = parts.getOrNull(2)?.trim() ?: ""

        if (summary.isEmpty()) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = context.checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Log.d(TAG, "POST_NOTIFICATIONS not granted — skipping notification")
                return
            }
        }

        val priority = when (urgency) {
            "critical" -> NotificationCompat.PRIORITY_HIGH
            "low"      -> NotificationCompat.PRIORITY_LOW
            else       -> NotificationCompat.PRIORITY_DEFAULT
        }

        val notifId = (summary + body).hashCode()

        val notification = NotificationCompat.Builder(context, CHANNEL_APP)
            .setContentTitle(summary)
            .apply { if (body.isNotEmpty()) setContentText(body) }
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setPriority(priority)
            .setAutoCancel(true)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(notifId, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to post notification: ${e.message}")
        }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 1_000L

        const val CHANNEL_APP = "app_notifications"
    }
}
