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
            } catch (e: Exception) {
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
        val pendingLinks = mutableListOf<Pair<File, File>>()

        while (true) {
            currentCoroutineContext().ensureActive()
            val entry = tarIn.nextEntry as? TarArchiveEntry ?: break
            consumed += entry.size

            if (firstEntry) {
                firstEntry = false
                topLevelDir = ArchivePlan.topLevelPrefix(entry.name)
            }
            val entryName = ArchivePlan.relativePath(entry.name, topLevelDir) ?: continue

            val outputFile = File(destDir, entryName).absoluteFile.normalize()
            if (!ArchivePlan.contained(safeDestPath, outputFile.path, File.separator)) continue

            if (entry.isDirectory) {
                if (outputFile.path !in createdDirs) {
                    outputFile.mkdirs()
                    createdDirs.add(outputFile.path)
                }
                ArchivePlan.permissionBits(entry.mode)?.let { applyMode(outputFile, it) }
                continue
            }

            outputFile.parentFile?.path?.let { parent ->
                if (parent !in createdDirs) {
                    outputFile.parentFile?.mkdirs()
                    createdDirs.add(parent)
                }
            }

            val mode = ArchivePlan.permissionBits(entry.mode)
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
            } else if (entry.isLink) {
                val targetName = ArchivePlan.relativePath(entry.linkName, topLevelDir) ?: entry.linkName
                val target = File(destDir, targetName).absoluteFile.normalize()
                if (ArchivePlan.contained(safeDestPath, target.path, File.separator) && target.exists()) {
                    outputFile.delete()
                    linkOrCopy(target, outputFile)
                } else if (ArchivePlan.contained(safeDestPath, target.path, File.separator)) {
                    pendingLinks += outputFile to target
                }
            } else {
                outputFile.outputStream().use { out -> tarIn.copyTo(out) }
                mode?.let { applyMode(outputFile, it) }
            }

            if (consumed - lastReport > totalSize / 100) {
                lastReport = consumed
                onProgress((consumed.toFloat() / totalSize).coerceIn(0f, 1f))
            }
        }
        for ((link, target) in pendingLinks) {
            currentCoroutineContext().ensureActive()
            if (target.exists()) {
                link.delete()
                linkOrCopy(target, link)
            }
        }
        onProgress(1f)
    }

    private fun linkOrCopy(target: File, link: File) {
        try {
            Os.link(target.absolutePath, link.absolutePath)
        } catch (_: Exception) {
            if (target.isFile) target.copyTo(link, overwrite = true)
        }
    }

    private fun applyMode(file: File, bits: Int) {
        try {
            Os.chmod(file.absolutePath, bits)
        } catch (_: Exception) {}
    }
}
