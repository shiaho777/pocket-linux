package dev.pocketlinux.core

import android.util.Log
import java.io.File

private const val TAG = "CpuAffinityManager"

object CpuAffinityManager {

    fun getPerformanceCores(): String? {
        return try {
            val cpuDir = File("/sys/devices/system/cpu")
            if (!cpuDir.exists()) return null

            data class CpuInfo(val id: Int, val maxFreqKhz: Long)

            val cpus: List<CpuInfo> = cpuDir
                .listFiles { f -> f.isDirectory && f.name.matches(Regex("cpu[0-9]+")) }
                ?.mapNotNull { dir ->
                    val id = dir.name.removePrefix("cpu").toIntOrNull() ?: return@mapNotNull null
                    val freqFile = File(dir, "cpufreq/cpuinfo_max_freq")
                    if (!freqFile.canRead()) return@mapNotNull null
                    val freq = freqFile.readText().trim().toLongOrNull() ?: return@mapNotNull null
                    CpuInfo(id, freq)
                }
                ?.sortedBy { it.id }
                ?: return null

            if (cpus.isEmpty()) return null

            val maxFreq = cpus.maxOf { it.maxFreqKhz }
            val minFreq = cpus.minOf { it.maxFreqKhz }

            if (maxFreq == 0L || (maxFreq - minFreq) * 100L / maxFreq < 20L) return null

            val perfCores = cpus
                .filter { it.maxFreqKhz == maxFreq }
                .joinToString(",") { it.id.toString() }

            Log.i(TAG, "Performance cores: [$perfCores] @ ${maxFreq / 1000} MHz " +
                    "(efficiency @ ${minFreq / 1000} MHz, total=${cpus.size})")
            perfCores

        } catch (e: Exception) {
            Log.d(TAG, "CPU topology read failed: ${e.message}")
            null
        }
    }

    fun getProcessPid(process: Process): Long? {
        return try {
            val f = process.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            (f.get(process) as? Int)?.toLong()
        } catch (e: Exception) {
            Log.d(TAG, "Cannot read process PID: ${e.message}")
            null
        }
    }

    fun setAffinity(pid: Long, cpuList: String): Boolean {
        return try {
            val proc = Runtime.getRuntime()
                .exec(arrayOf("taskset", "-cp", cpuList, pid.toString()))
            val exit = proc.waitFor()
            if (exit == 0) {
                Log.d(TAG, "CPU affinity set: pid=$pid cores=[$cpuList]")
            } else {
                Log.d(TAG, "taskset non-zero exit=$exit for pid=$pid")
            }
            exit == 0
        } catch (e: Exception) {
            Log.d(TAG, "taskset exec failed for pid=$pid: ${e.message}")
            false
        }
    }
}
