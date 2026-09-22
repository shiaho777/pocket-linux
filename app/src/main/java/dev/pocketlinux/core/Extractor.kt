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
import java.io.InputStream

object Extractor {

    enum class Format { ZSTD, XZ, TAR }

    suspend fun extract(archive: File, destDir: File, onProgress: (Float) -> Unit = {}): Result<Unit> {
        val format = when {
            archive.name.endsWith(".zst") -> Format.ZSTD
            archive.name.endsWith(".xz") -> Format.XZ
            archive.name.endsWith(".tar") -> Format.TAR
            else -> return Result.failure(
                Exception("Unsupported archive format: ${archive.name}")
            )
        }
        return extract(FileInputStream(archive), format, destDir, archive.length(), onProgress)
    }

    /** Stream variant — used by SAF imports where we only have an InputStream.
     *  `compressedSize` drives progress reporting; pass 0 for indeterminate. */
    suspend fun extract(
        input: InputStream,
        format: Format,
        destDir: File,
        compressedSize: Long,
        onProgress: (Float) -> Unit = {}
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                destDir.mkdirs()
                val totalSize = compressedSize.coerceAtLeast(1L)
                BufferedInputStream(input).use { bis ->
                    val compressor: InputStream = when (format) {
                        Format.ZSTD -> ZstdCompressorInputStream(bis)
                        Format.XZ -> XZCompressorInputStream(bis)
                        Format.TAR -> bis
                    }
                    compressor.use { cin ->
                        TarArchiveInputStream(cin).use { tar ->
                            extractTar(tar, destDir, totalSize, onProgress)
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

    /** Sniff compression format from the leading magic bytes. The caller must
     *  pass a stream that supports mark/reset (BufferedInputStream does). */
    fun sniffFormat(input: InputStream): Format {
        input.mark(8)
        val head = ByteArray(6)
        val n = input.read(head)
        input.reset()
        if (n >= 4) {
            // zstd frame magic 28 B5 2F FD (little-endian 0xFD2FB528)
            if (head[0] == 0x28.toByte() && head[1] == 0xB5.toByte() &&
                head[2] == 0x2F.toByte() && head[3] == 0xFD.toByte()
            ) return Format.ZSTD
            // xz magic FD 37 7A 58 5A 00
            if (head[0] == 0xFD.toByte() && head[1] == 0x37.toByte() &&
                head[2] == 0x7A.toByte() && head[3] == 0x58.toByte()
            ) return Format.XZ
        }
        return Format.TAR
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
