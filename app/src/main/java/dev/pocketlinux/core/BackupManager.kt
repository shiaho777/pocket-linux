package dev.pocketlinux.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream

private const val TAG = "BackupManager"

class BackupManager(private val context: Context) {

    private val _backupState = MutableStateFlow<BackupState>(BackupState.Idle)
    val backupState: StateFlow<BackupState> = _backupState.asStateFlow()

    fun getBackups(): List<BackupInfo> {
        val backupsDir = Config.getBackupsDir(context)
        if (!backupsDir.exists()) return emptyList()

        return backupsDir.listFiles()
            ?.filter { it.name.endsWith(".tar.zst") }
            ?.map { file ->
                BackupInfo(
                    file = file,
                    name = file.nameWithoutExtension
                        .removeSuffix(".tar")
                        .replace("_backup_", " - "),
                    size = file.length(),
                    createdAt = file.lastModified()
                )
            }
            ?.sortedByDescending { it.createdAt }
            ?: emptyList()
    }

    suspend fun backup(
        distroId: String,
        systemId: String? = null,
        backupName: String? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val rootfsDir = Config.resolveRootfsDir(context, distroId, systemId)
            if (!rootfsDir.exists()) {
                return@withContext Result.failure(Exception("Rootfs not found: ${rootfsDir.absolutePath}"))
            }

            _backupState.value = BackupState.InProgress(0f, "准备备份...")

            val backupsDir = Config.getBackupsDir(context)
            backupsDir.mkdirs()

            val timestamp = System.currentTimeMillis()
            val name = backupName ?: "${distroId}_backup_$timestamp"
            val backupFile = File(backupsDir, "$name.tar.zst")

            Log.i(TAG, "Starting backup: ${rootfsDir.absolutePath} → ${backupFile.absolutePath}")

            val nativeTar = findNativeBinary("tar")
            val nativeZstd = findNativeBinary("zstd")
            if (nativeTar != null && nativeZstd != null) {
                _backupState.value = BackupState.InProgress(0.01f, "正在备份 (native)...")
                val cmd = listOf(
                    nativeTar, "-I", "$nativeZstd -3 -T0",
                    "-cf", backupFile.absolutePath,
                    "-C", rootfsDir.absolutePath, "."
                )
                Log.d(TAG, "Native tar backup: ${cmd.joinToString(" ")}")
                val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
                val estimatedSize = calculateDirSize(rootfsDir) / 3
                val pollJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                    while (isActive) {
                        val progress = if (estimatedSize > 0)
                            minOf(backupFile.length().toFloat() / estimatedSize, 0.95f) else 0f
                        _backupState.value = BackupState.InProgress(progress, "正在备份 (native)...")
                        delay(500)
                    }
                }
                val exitCode = withContext(Dispatchers.IO) { process.waitFor() }
                pollJob.cancel()
                if (exitCode == 0) {
                    Log.i(TAG, "Native backup completed: ${backupFile.absolutePath} (${backupFile.length()} bytes)")
                    _backupState.value = BackupState.Completed(backupFile)
                    return@withContext Result.success(backupFile)
                }
                Log.w(TAG, "Native tar backup failed (exit=$exitCode), falling back to Java")
                backupFile.delete()
            }

            _backupState.value = BackupState.InProgress(0f, "计算文件大小...")
            val totalSize = calculateDirSize(rootfsDir)
            var processedSize = 0L

            FileOutputStream(backupFile).use { fos ->
                BufferedOutputStream(fos).use { bos ->
                    ZstdCompressorOutputStream(bos, 3).use { zstdOut ->
                        TarArchiveOutputStream(zstdOut).use { tarOut ->
                            tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                            tarOut.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

                            _backupState.value = BackupState.InProgress(0.01f, "正在备份...")

                            processedSize = addDirToTar(
                                tarOut, rootfsDir, "", totalSize, processedSize
                            )
                        }
                    }
                }
            }

            Log.i(TAG, "Backup completed: ${backupFile.absolutePath} (${backupFile.length()} bytes)")
            _backupState.value = BackupState.Completed(backupFile)
            Result.success(backupFile)

        } catch (e: Exception) {
            Log.e(TAG, "Backup failed", e)
            _backupState.value = BackupState.Error(e.message ?: "Unknown error")
            Result.failure(e)
        }
    }

    suspend fun restore(
        backupFile: File,
        distroId: String,
        systemId: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (!backupFile.exists()) {
                return@withContext Result.failure(Exception("Backup file not found: ${backupFile.absolutePath}"))
            }

            _backupState.value = BackupState.InProgress(0f, "准备恢复...")

            val rootfsDir = Config.getSystemRootfs(context, distroId, systemId)
            val systemDir = Config.getSystemDir(context, distroId, systemId)
            systemDir.mkdirs()
            rootfsDir.mkdirs()

            Log.i(TAG, "Restoring backup: ${backupFile.absolutePath} → ${rootfsDir.absolutePath}")

            val totalSize = backupFile.length()
            var extractedSize = 0L

            FileInputStream(backupFile).use { fis ->
                ZstdCompressorInputStream(fis).use { zstdIn ->
                    TarArchiveInputStream(zstdIn).use { tarIn ->
                        var entry = tarIn.nextEntry as? TarArchiveEntry

                        while (entry != null) {
                            currentCoroutineContext().ensureActive()

                            val outputFile = File(rootfsDir, entry.name)

                            if (entry.isDirectory) {
                                outputFile.mkdirs()
                            } else {
                                outputFile.parentFile?.mkdirs()

                                if (entry.isSymbolicLink) {
                                    try {
                                        outputFile.delete()
                                        android.system.Os.symlink(entry.linkName, outputFile.absolutePath)
                                    } catch (e: Exception) {
                                        Log.w(TAG, "Failed to create symlink: ${e.message}")
                                    }
                                } else {
                                    outputFile.outputStream().use { out ->
                                        val buffer = ByteArray(262144)
                                        var bytesRead: Int
                                        while (tarIn.read(buffer).also { bytesRead = it } != -1) {
                                            currentCoroutineContext().ensureActive()
                                            out.write(buffer, 0, bytesRead)
                                            extractedSize += bytesRead
                                        }
                                    }

                                    val mode = entry.mode
                                    if (mode and 0b001_000_000 != 0) {
                                        outputFile.setExecutable(true, false)
                                    }
                                }
                            }

                            val estimatedProgress = minOf(
                                (extractedSize.toFloat() / (totalSize * 3).toFloat()),
                                0.99f
                            )
                            _backupState.value = BackupState.InProgress(estimatedProgress, "正在恢复...")

                            entry = tarIn.nextEntry as? TarArchiveEntry
                        }
                    }
                }
            }

            Log.i(TAG, "Restore completed: ${rootfsDir.absolutePath}")
            _backupState.value = BackupState.Completed(rootfsDir)
            Result.success(Unit)

        } catch (e: Exception) {
            Log.e(TAG, "Restore failed", e)
            _backupState.value = BackupState.Error(e.message ?: "Unknown error")
            Result.failure(e)
        }
    }

    fun deleteBackup(backupFile: File): Boolean {
        return try {
            backupFile.delete()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete backup", e)
            false
        }
    }

    suspend fun estimateBackupSize(distroId: String, systemId: String? = null): Long = withContext(Dispatchers.IO) {
        val rootfsDir = Config.resolveRootfsDir(context, distroId, systemId)
        if (!rootfsDir.exists()) return@withContext 0L
        calculateDirSize(rootfsDir) / 3
    }

    fun resetState() {
        _backupState.value = BackupState.Idle
    }

    private fun findNativeBinary(name: String): String? {
        val candidates = mutableListOf(
            "/system/bin/$name",
            "/system/xbin/$name"
        )
        val bootstrapBin = File(Config.getBootstrapDir(context), "usr/bin/$name")
        if (bootstrapBin.exists()) candidates.add(0, bootstrapBin.absolutePath)
        return candidates.firstOrNull { File(it).let { f -> f.exists() && f.canExecute() } }
    }

    private fun calculateDirSize(dir: File): Long {
        if (!dir.exists()) return 0L

        try {
            val proc = ProcessBuilder("du", "-sk", dir.absolutePath)
                .redirectErrorStream(true)
                .start()
            val line = proc.inputStream.bufferedReader().readLine() ?: ""
            proc.waitFor()
            val kb = line.substringBefore("\t").trim().toLongOrNull()
            if (kb != null && kb > 0) return kb * 1024L
        } catch (_: Exception) {}

        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private suspend fun addDirToTar(
        tarOut: TarArchiveOutputStream,
        sourceDir: File,
        basePath: String,
        totalSize: Long,
        initialProcessed: Long
    ): Long {
        var processedSize = initialProcessed
        val files = sourceDir.listFiles() ?: return processedSize

        for (file in files) {
            currentCoroutineContext().ensureActive()

            val entryName = if (basePath.isEmpty()) file.name else "$basePath/${file.name}"

            if (file.isDirectory) {
                val entry = TarArchiveEntry(file, "$entryName/")
                tarOut.putArchiveEntry(entry)
                tarOut.closeArchiveEntry()
                processedSize = addDirToTar(tarOut, file, entryName, totalSize, processedSize)
            } else {
                try {

                    val canonicalPath = file.canonicalPath
                    val absolutePath = file.absolutePath
                    if (canonicalPath != absolutePath) {

                        val entry = TarArchiveEntry(entryName, TarArchiveEntry.LF_SYMLINK)
                        val linkTarget = java.nio.file.Files.readSymbolicLink(file.toPath()).toString()
                        entry.linkName = linkTarget
                        tarOut.putArchiveEntry(entry)
                        tarOut.closeArchiveEntry()
                    } else {
                        val entry = TarArchiveEntry(file, entryName)
                        tarOut.putArchiveEntry(entry)
                        FileInputStream(file).use { fis ->
                        val buffer = ByteArray(262144)
                        var bytesRead: Int
                        while (fis.read(buffer).also { bytesRead = it } != -1) {
                                currentCoroutineContext().ensureActive()
                                tarOut.write(buffer, 0, bytesRead)
                                processedSize += bytesRead
                            }
                        }
                        tarOut.closeArchiveEntry()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Skipping file $entryName: ${e.message}")
                }
            }

            val progress = if (totalSize > 0) {
                minOf(processedSize.toFloat() / totalSize.toFloat(), 0.99f)
            } else 0f
            _backupState.value = BackupState.InProgress(progress, "正在备份...")
        }

        return processedSize
    }

    sealed class BackupState {
        data object Idle : BackupState()
        data class InProgress(val progress: Float, val message: String) : BackupState()
        data class Completed(val file: File) : BackupState()
        data class Error(val message: String) : BackupState()
    }

    data class BackupInfo(
        val file: File,
        val name: String,
        val size: Long,
        val createdAt: Long
    )
}
