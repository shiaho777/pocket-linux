package dev.pocketlinux.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class StorageManager(private val context: Context) {

    suspend fun getSystemDiskUsage(distroId: String, systemId: String? = null): Long =
        withContext(Dispatchers.IO) {
            val rootfsDir = Config.resolveRootfsDir(context, distroId, systemId)
            calculateDirSize(rootfsDir)
        }

    suspend fun getDownloadCacheSize(): Long = withContext(Dispatchers.IO) {
        calculateDirSize(Config.getDownloadsDir(context))
    }

    suspend fun getTmpCacheSize(): Long = withContext(Dispatchers.IO) {
        calculateDirSize(Config.getTmpDir(context))
    }

    suspend fun getBackupSize(): Long = withContext(Dispatchers.IO) {
        calculateDirSize(Config.getBackupsDir(context))
    }

    suspend fun getTotalDistrosSize(): Long = withContext(Dispatchers.IO) {
        calculateDirSize(Config.getDistrosDir(context))
    }

    suspend fun cleanDownloadCache(): Boolean = withContext(Dispatchers.IO) {
        deleteDirectoryContents(Config.getDownloadsDir(context))
    }

    suspend fun cleanTmpCache(): Boolean = withContext(Dispatchers.IO) {
        deleteDirectoryContents(Config.getTmpDir(context))
    }

    private fun calculateDirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()

        try {
            val proc = ProcessBuilder("du", "-sk", dir.absolutePath)
                .redirectErrorStream(true)
                .start()
            val line = proc.inputStream.bufferedReader().readLine() ?: ""
            proc.waitFor()
            val kb = line.substringBefore("\t").trim().toLongOrNull()
            if (kb != null && kb > 0) return kb * 1024L
        } catch (_: Exception) {}

        var size = 0L
        val files = dir.listFiles() ?: return 0L
        for (file in files) {
            size += if (file.isDirectory) calculateDirSize(file) else file.length()
        }
        return size
    }

    private fun deleteDirectoryContents(dir: File): Boolean {
        if (!dir.exists()) return true
        val files = dir.listFiles() ?: return true
        var success = true
        for (file in files) {
            if (file.isDirectory) {
                if (!file.deleteRecursively()) {
                    success = false
                }
            } else {
                if (!file.delete()) {
                    success = false
                }
            }
        }
        return success
    }

    companion object {

        fun formatSize(bytes: Long): String {
            return when {
                bytes < 1024 -> "$bytes B"
                bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
                bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
                else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
            }
        }
    }
}
