package dev.pocketlinux.core

import android.os.Build
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream

object Extractor {

    suspend fun extract(archive: File, destDir: File, onProgress: (Float) -> Unit = {}): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                destDir.mkdirs()
                val totalSize = archive.length().coerceAtLeast(1L)
                FileInputStream(archive).use { fis ->
                    BufferedInputStream(fis).use { bis ->
                        val compressor = when {
                            archive.name.endsWith(".zst") -> ZstdCompressorInputStream(bis)
                            archive.name.endsWith(".xz") -> XZCompressorInputStream(bis)
                            else -> return@withContext Result.failure(
                                Exception("Unsupported archive format: ${archive.name}")
                            )
                        }
                        compressor.use { cin ->
                            TarArchiveInputStream(cin).use { tar ->
                                extractTar(tar, destDir, totalSize, onProgress)
                            }
                        }
                    }
                }
                Result.success(Unit)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }

    private suspend fun extractTar(
        tarIn: TarArchiveInputStream,
        destDir: File,
        totalSize: Long,
        onProgress: (Float) -> Unit
    ) {
        val safeDestPath = destDir.absoluteFile.normalize().path
        var consumed = 0L
        var lastReport = 0L
        var topLevelDir: String? = null
        var firstEntry = true
        val createdDirs = HashSet<String>(2048)

        while (true) {
            currentCoroutineContext().ensureActive()
            val entry = tarIn.nextEntry as? TarArchiveEntry ?: break
            consumed += entry.size

            var entryName = entry.name
            if (firstEntry) {
                firstEntry = false
                val slash = entryName.indexOf('/')
                if (slash > 0) topLevelDir = entryName.substring(0, slash + 1)
            }
            if (topLevelDir != null && entryName.startsWith(topLevelDir)) {
                entryName = entryName.substring(topLevelDir.length)
                if (entryName.isEmpty()) continue
            }

            val outputFile = File(destDir, entryName).absoluteFile.normalize()
            if (outputFile.path != safeDestPath &&
                !outputFile.path.startsWith("$safeDestPath${File.separator}")
            ) continue

            if (entry.isDirectory) {
                if (outputFile.path !in createdDirs) {
                    outputFile.mkdirs()
                    createdDirs.add(outputFile.path)
                }
                applyMode(outputFile, entry.mode)
                continue
            }

            outputFile.parentFile?.path?.let { parent ->
                if (parent !in createdDirs) {
                    outputFile.parentFile?.mkdirs()
                    createdDirs.add(parent)
                }
            }

            if (entry.isSymbolicLink) {
                outputFile.delete()
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        Os.symlink(entry.linkName, outputFile.absolutePath)
                    } else {
                        throw UnsupportedOperationException()
                    }
                } catch (_: Exception) {
                    File(outputFile.path + ".symlink").writeText(entry.linkName)
                }
            } else {
                outputFile.outputStream().use { out -> tarIn.copyTo(out) }
                applyMode(outputFile, entry.mode)
            }

            if (consumed - lastReport > totalSize / 100) {
                lastReport = consumed
                onProgress((consumed.toFloat() / totalSize).coerceIn(0f, 1f))
            }
        }
        onProgress(1f)
    }

    private fun applyMode(file: File, mode: Int) {
        if (mode <= 0) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                Os.chmod(file.absolutePath, mode and 0xFFF)
            }
        } catch (_: Exception) {
        }
    }
}
