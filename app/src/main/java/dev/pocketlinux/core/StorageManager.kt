package dev.pocketlinux.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 存储管理器
 * 
 * 提供磁盘使用量统计和清理功能
 */
class StorageManager(private val context: Context) {

    /**
     * 获取指定系统的 rootfs 磁盘使用量
     */
    suspend fun getSystemDiskUsage(distroId: String, systemId: String? = null): Long =
        withContext(Dispatchers.IO) {
            val rootfsDir = Config.resolveRootfsDir(context, distroId, systemId)
            calculateDirSize(rootfsDir)
        }

    /**
     * 获取下载缓存大小
     */
    suspend fun getDownloadCacheSize(): Long = withContext(Dispatchers.IO) {
        calculateDirSize(Config.getDownloadsDir(context))
    }

    /**
     * 获取临时文件大小
     */
    suspend fun getTmpCacheSize(): Long = withContext(Dispatchers.IO) {
        calculateDirSize(Config.getTmpDir(context))
    }

    /**
     * 获取备份文件大小
     */
    suspend fun getBackupSize(): Long = withContext(Dispatchers.IO) {
        calculateDirSize(Config.getBackupsDir(context))
    }

    /**
     * 获取所有发行版总占用
     */
    suspend fun getTotalDistrosSize(): Long = withContext(Dispatchers.IO) {
        calculateDirSize(Config.getDistrosDir(context))
    }

    /**
     * 清空下载缓存
     */
    suspend fun cleanDownloadCache(): Boolean = withContext(Dispatchers.IO) {
        deleteDirectoryContents(Config.getDownloadsDir(context))
    }

    /**
     * 清空临时文件
     */
    suspend fun cleanTmpCache(): Boolean = withContext(Dispatchers.IO) {
        deleteDirectoryContents(Config.getTmpDir(context))
    }

    /**
     * 递归计算目录大小
     */
    private fun calculateDirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()

        var size = 0L
        val files = dir.listFiles() ?: return 0L
        for (file in files) {
            size += if (file.isDirectory) {
                calculateDirSize(file)
            } else {
                file.length()
            }
        }
        return size
    }

    /**
     * 删除目录内容（不删除目录本身）
     */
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
        /**
         * 格式化文件大小
         */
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
