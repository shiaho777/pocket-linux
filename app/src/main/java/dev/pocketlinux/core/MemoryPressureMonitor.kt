package dev.pocketlinux.core

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

private const val TAG = "MemoryPressureMonitor"

enum class MemoryPressureLevel {

    NORMAL,

    LOW,

    CRITICAL
}

data class MemorySnapshot(
    val level: MemoryPressureLevel,
    val availableMb: Long,
    val totalMb: Long,
    val availablePercent: Int
)

class MemoryPressureMonitor(private val context: Context) {

    private var scope: CoroutineScope? = null
    private var monitorJob: Job? = null

    private val _pressureLevel = MutableStateFlow(MemoryPressureLevel.NORMAL)
    val pressureLevel: StateFlow<MemoryPressureLevel> = _pressureLevel.asStateFlow()

    private val _snapshot = MutableStateFlow(MemorySnapshot(MemoryPressureLevel.NORMAL, 0, 0, 100))
    val snapshot: StateFlow<MemorySnapshot> = _snapshot.asStateFlow()

    fun start() {
        if (monitorJob?.isActive == true) return
        val newScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = newScope
        monitorJob = newScope.launch {
            Log.i(TAG, "Memory pressure monitor started")
            while (isActive) {
                poll()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        monitorJob?.cancel()
        monitorJob = null
        scope?.cancel()
        scope = null
        _pressureLevel.value = MemoryPressureLevel.NORMAL
    }

    private fun poll() {
        val snap = readFromProcMeminfo() ?: readFromActivityManager()
        if (snap == null) {
            Log.w(TAG, "Unable to read memory info")
            return
        }

        val previous = _pressureLevel.value
        _snapshot.value = snap
        _pressureLevel.value = snap.level

        if (snap.level != previous) {
            Log.w(TAG, "Memory pressure: $previous → ${snap.level} " +
                    "(${snap.availableMb}MB / ${snap.totalMb}MB = ${snap.availablePercent}%)")
        }
    }

    private fun readFromProcMeminfo(): MemorySnapshot? {
        return try {
            val lines = File("/proc/meminfo").readLines()
            var memTotalKb: Long? = null
            var memAvailableKb: Long? = null

            for (line in lines) {
                when {
                    line.startsWith("MemTotal:") -> {
                        memTotalKb = parseMemInfoLine(line)
                    }
                    line.startsWith("MemAvailable:") -> {
                        memAvailableKb = parseMemInfoLine(line)
                    }
                }
                if (memTotalKb != null && memAvailableKb != null) break
            }

            if (memTotalKb == null || memAvailableKb == null || memTotalKb == 0L) return null

            val totalMb = memTotalKb / 1024
            val availMb = memAvailableKb / 1024
            val percent = ((memAvailableKb * 100) / memTotalKb).toInt()
            val level = classifyPressure(percent, availMb)

            MemorySnapshot(level, availMb, totalMb, percent)
        } catch (e: Exception) {
            null
        }
    }

    private fun readFromActivityManager(): MemorySnapshot? {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)

            val totalMb = memInfo.totalMem / (1024 * 1024)
            val availMb = memInfo.availMem / (1024 * 1024)
            val percent = if (memInfo.totalMem > 0) {
                ((memInfo.availMem * 100) / memInfo.totalMem).toInt()
            } else 100

            val level = if (memInfo.lowMemory) {
                MemoryPressureLevel.CRITICAL
            } else {
                classifyPressure(percent, availMb)
            }

            MemorySnapshot(level, availMb, totalMb, percent)
        } catch (e: Exception) {
            null
        }
    }

    private fun parseMemInfoLine(line: String): Long? {

        return line.substringAfter(':').trim().substringBefore(' ').toLongOrNull()
    }

    private fun classifyPressure(availablePercent: Int, availableMb: Long): MemoryPressureLevel = when {
        availablePercent < THRESHOLD_CRITICAL_PCT || availableMb < THRESHOLD_CRITICAL_MB -> MemoryPressureLevel.CRITICAL
        availablePercent < THRESHOLD_LOW_PCT || availableMb < THRESHOLD_LOW_MB -> MemoryPressureLevel.LOW
        else -> MemoryPressureLevel.NORMAL
    }

    companion object {

        private const val POLL_INTERVAL_MS = 3_000L

        private const val THRESHOLD_CRITICAL_PCT = 10

        private const val THRESHOLD_CRITICAL_MB = 150L

        private const val THRESHOLD_LOW_PCT = 25

        private const val THRESHOLD_LOW_MB = 300L
    }
}
