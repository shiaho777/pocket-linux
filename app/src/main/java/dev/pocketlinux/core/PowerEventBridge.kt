package dev.pocketlinux.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.util.Log
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "PowerEventBridge"

class PowerEventBridge(private val context: Context) {

    private val eventFile    = File(context.cacheDir, "pocketlinux-power-event")

    private val batteryFile  = File(context.cacheDir, "pocketlinux-battery")
    private val xdgOpenFile  = File(context.cacheDir, "pocketlinux-xdg-open")

    private var receiver: BroadcastReceiver? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var lastBatteryPct = -1

    fun start() {
        if (receiver != null) return

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }

        receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val event: String? = when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> "screen_off"
                    Intent.ACTION_SCREEN_ON  -> "screen_on"
                    Intent.ACTION_BATTERY_LOW -> {
                        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                        "battery_low:$level"
                    }
                    Intent.ACTION_BATTERY_OKAY -> "battery_okay"
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val level  = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                        val scale  = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                        val pct = if (scale > 0) (level * 100 / scale) else level

                        if (pct >= 0) {
                            val chargingStr = when {
                                plugged != 0 -> "Charging"
                                status == BatteryManager.BATTERY_STATUS_FULL -> "Full"
                                else -> "Discharging"
                            }
                            try {
                                batteryFile.writeText(
                                    "Battery: $pct% ($chargingStr)\n" +
                                    "Status:  $chargingStr\n" +
                                    "Level:   $pct\n"
                                )
                            } catch (_: Exception) {}
                        }

                        if (pct < 0 || pct == lastBatteryPct || pct % 5 != 0) return
                        lastBatteryPct = pct
                        "battery_level:$pct"
                    }
                    else -> return
                }
                if (event == null) return
                try {
                    eventFile.writeText(event)
                    Log.d(TAG, "Power event: $event")
                } catch (_: Exception) {}
            }
        }

        context.registerReceiver(receiver, filter)

        scope.launch {
            Log.d(TAG, "xdg-open bridge polling started")
            while (isActive) {
                try {
                    if (xdgOpenFile.exists()) {
                        val url = xdgOpenFile.readText().trim()
                        xdgOpenFile.delete()
                        if (url.isNotBlank()) {
                            Log.i(TAG, "xdg-open: $url")
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                            }
                            try {
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                Log.w(TAG, "xdg-open failed for '$url': ${e.message}")
                            }
                        }
                    }
                } catch (_: Exception) {}
                delay(500)
            }
        }

        Log.d(TAG, "Power event bridge started")
    }

    fun stop() {
        receiver?.let {
            try { context.unregisterReceiver(it) } catch (_: Exception) {}
        }
        receiver = null
        scope.cancel()
        eventFile.delete()
        batteryFile.delete()
        lastBatteryPct = -1
        Log.d(TAG, "Power event bridge stopped")
    }
}
