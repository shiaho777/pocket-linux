package dev.pocketlinux.core

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

private const val TAG = "ThermalThrottleMonitor"

enum class ThermalLevel(

    val frameSkipCount: Int,

    val label: String
) {

    NORMAL(0, "normal"),

    WARM(1, "warm"),

    HOT(3, "hot"),

    CRITICAL(11, "critical")
}

class ThermalThrottleMonitor(private val context: Context) {

    private var scope: CoroutineScope? = null
    private var pollJob: Job? = null

    private val _thermalLevel = MutableStateFlow(ThermalLevel.NORMAL)
    val thermalLevel: StateFlow<ThermalLevel> = _thermalLevel.asStateFlow()

    @Volatile
    var currentTempCelsius: Int = 0
        private set

    private var hasSystemListener = false

    @Volatile private var thermalListenerRef: Any? = null

    fun start() {
        if (pollJob?.isActive == true) return

        val newScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = newScope

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager

                val listener = PowerManager.OnThermalStatusChangedListener { status ->
                    val level = mapThermalStatus(status)
                    onLevelChanged(level, "system-listener")
                }
                thermalListenerRef = listener
                pm.addThermalStatusListener(listener)
                hasSystemListener = true
                Log.i(TAG, "Thermal status listener registered (API 29+)")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register thermal listener: ${e.message}")
            }
        }

        pollJob = newScope.launch {
            Log.i(TAG, "Thermal polling started (interval=${POLL_INTERVAL_MS}ms)")
            while (isActive) {
                pollThermalZones()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        scope?.cancel()
        scope = null
        _thermalLevel.value = ThermalLevel.NORMAL
        currentTempCelsius = 0

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasSystemListener) {
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager

                @Suppress("UNCHECKED_CAST")
                val listener = thermalListenerRef as? PowerManager.OnThermalStatusChangedListener
                listener?.let { pm.removeThermalStatusListener(it) }
            } catch (_: Exception) {}
            hasSystemListener = false
            thermalListenerRef = null
        }
    }

    private fun mapThermalStatus(status: Int): ThermalLevel {

        return when {
            status >= 5 -> ThermalLevel.CRITICAL
            status >= 3 -> ThermalLevel.HOT
            status >= 1 -> ThermalLevel.WARM
            else -> ThermalLevel.NORMAL
        }
    }

    private fun pollThermalZones() {
        val maxTemp = readMaxThermalZoneTemp()
        if (maxTemp <= 0) return

        currentTempCelsius = maxTemp

        if (!hasSystemListener) {
            val level = classifyTemperature(maxTemp)
            onLevelChanged(level, "polling ${maxTemp}°C")
        }
    }

    private fun readMaxThermalZoneTemp(): Int {
        return try {
            val thermalDir = File("/sys/class/thermal")
            if (!thermalDir.exists()) return 0

            thermalDir.listFiles { f -> f.name.startsWith("thermal_zone") }
                ?.mapNotNull { zone ->
                    val tempFile = File(zone, "temp")
                    if (tempFile.canRead()) {
                        tempFile.readText().trim().toIntOrNull()?.let { millideg ->
                            millideg / 1000
                        }
                    } else null
                }
                ?.maxOrNull() ?: 0
        } catch (e: Exception) {
            0
        }
    }

    private fun classifyTemperature(tempCelsius: Int): ThermalLevel = when {
        tempCelsius >= THRESHOLD_CRITICAL -> ThermalLevel.CRITICAL
        tempCelsius >= THRESHOLD_HOT -> ThermalLevel.HOT
        tempCelsius >= THRESHOLD_WARM -> ThermalLevel.WARM
        else -> ThermalLevel.NORMAL
    }

    private fun onLevelChanged(newLevel: ThermalLevel, source: String) {
        val previous = _thermalLevel.value
        if (newLevel != previous) {
            _thermalLevel.value = newLevel
            Log.w(TAG, "Thermal: ${previous.label} → ${newLevel.label} " +
                    "(source=$source, temp=${currentTempCelsius}°C, " +
                    "frameSkip=${newLevel.frameSkipCount})")

            if (newLevel >= ThermalLevel.HOT) {
                logCpuFrequency()
            }
        }
    }

    private fun logCpuFrequency() {
        try {
            val cpu0Freq = File("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq")
            if (cpu0Freq.canRead()) {
                val freqKhz = cpu0Freq.readText().trim().toIntOrNull() ?: return
                Log.i(TAG, "CPU0 frequency: ${freqKhz / 1000} MHz")
            }
        } catch (_: Exception) {}
    }

    companion object {

        private const val POLL_INTERVAL_MS = 3_000L

        private const val THRESHOLD_WARM = 42
        private const val THRESHOLD_HOT = 50
        private const val THRESHOLD_CRITICAL = 58
    }
}
