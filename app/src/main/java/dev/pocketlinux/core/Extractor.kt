package dev.pocketlinux.core

import android.os.Build
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

object Extractor {

    enum class Format { ZSTD, XZ, GZIP, TAR }

    suspend fun extract(archive: File, destDir: File, onProgress: (Float) -> Unit = {}): Result<Unit> {
        val format = when {
            archive.name.endsWith(".zst") -> Format.ZSTD
            archive.name.endsWith(".xz") -> Format.XZ
            archive.name.endsWith(".gz") || archive.name.endsWith(".tgz") -> Format.GZIP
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
                        Format.GZIP -> GzipCompressorInputStream(bis)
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
            // gzip magic 1F 8B
            if (head[0] == 0x1F.toByte() && head[1] == 0x8B.toByte()) return Format.GZIP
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
        val canonicalDest = destDir.canonicalPath
        var consumed = 0L
        var lastReport = 0L
        var topLevelDir: String? = null
        var firstEntry = true
        val createdDirs = HashSet<String>(2048)
        // canonicalPath resolves every component via realpath syscalls — far
        // too expensive per entry on a 100k-file rootfs. Cache the resolved
        // parent dirs; entries arrive in tar order so a dir is reused by all
        // its children. Only symlink creation can change a resolution, and
        // those paths are invalidated below.
        val canonicalDirCache = HashMap<String, String>(2048)
        // Files we created ourselves this run can't be planted symlinks —
        // skip the per-file lstat for them. Pre-existing files (e.g. an
        // extract over an old tree) still get the full check.
        val createdFiles = HashSet<String>(4096)
        // Hardlinks whose target hasn't been extracted yet (tar order can
        // put the link first) — retried once the whole archive is read.
        val pendingLinks = mutableListOf<Pair<File, File>>()

        while (true) {
            currentCoroutineContext().ensureActive()
            val entry = tarIn.nextEntry as? TarArchiveEntry ?: break
            consumed += entry.size

            var entryName = entry.name
            if (firstEntry) {
                firstEntry = false
                // Only a leading DIRECTORY entry marks a wrapper prefix to
                // strip. A leading regular file ("rootfs/ok.txt") must not
                // make every later "rootfs/…" entry lose its first component.
                if (entry.isDirectory) {
                    val slash = entryName.indexOf('/')
                    if (slash > 0) topLevelDir = entryName.substring(0, slash + 1)
                }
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
                // mkdirs() through a planted symlink chain creates dirs
                // OUTSIDE destDir even when the entry name is lexically
                // in-bounds — apply the same canonical-parent check as files.
                val dirParent = outputFile.parentFile
                if (dirParent != null) {
                    val canonicalParent = canonicalDirCache.getOrPut(dirParent.path) {
                        dirParent.canonicalPath
                    }
                    if (!isWithin(canonicalParent, canonicalDest)) continue
                }
                if (outputFile.path !in createdDirs) {
                    outputFile.mkdirs()
                    createdDirs.add(outputFile.path)
                }
                // mkdirs() can materialize intermediate dirs whose cached
                // resolutions predate their existence — drop those entries.
                var p = outputFile.parentFile
                while (p != null && p.path != safeDestPath) {
                    if (canonicalDirCache.remove(p.path) == null) break
                    p = p.parentFile
                }
                applyMode(outputFile, entry.mode)
                continue
            }

            outputFile.parentFile?.path?.let { parent ->
                if (parent !in createdDirs) {
                    outputFile.parentFile?.mkdirs()
                    createdDirs.add(parent)
                    // Same stale-cache hazard as the directory branch above.
                    var p = outputFile.parentFile
                    while (p != null && p.path != safeDestPath) {
                        if (canonicalDirCache.remove(p.path) == null) break
                        p = p.parentFile
                    }
                }
            }

            // Lexical containment is not enough: an earlier symlink entry could
            // make an in-bounds path resolve outside destDir. Check the real
            // (canonical) parent before creating anything through it.
            val parent = outputFile.parentFile
            if (parent != null) {
                val canonicalParent = canonicalDirCache.getOrPut(parent.path) {
                    parent.canonicalPath
                }
                if (!isWithin(canonicalParent, canonicalDest)) continue
            }

            if (entry.isSymbolicLink) {
                // Reject symlinks whose target resolves outside destDir —
                // otherwise later entries could write through them (tar slip).
                // Absolute targets are interpreted relative to the archive root
                // (standard tar extraction behavior), never the host root.
                val linkBase = if (entry.linkName.startsWith("/")) destDir
                    else outputFile.parentFile ?: destDir
                val target = File(linkBase, entry.linkName.removePrefix("/")).absoluteFile.normalize()
                if (!isWithin(target.path, safeDestPath)) continue
                // Lexical normalization lies about symlinks: "s/../evil" with
                // s → "." normalizes inside destDir but resolves to destDir's
                // PARENT at runtime. Verify the target's existing prefix via
                // realpath; a not-yet-extracted tail is safe because writing
                // through this link later re-checks the canonical parent.
                var probe: File? = target
                while (probe != null && !probe.exists()) probe = probe.parentFile
                if (probe != null && !isWithin(probe.canonicalPath, canonicalDest)) continue
                // Absolute targets must be rewritten relative to the link's
                // own directory: a raw "/bin/busybox" would resolve against
                // the HOST root (broken) instead of the extracted rootfs.
                val linkText = if (entry.linkName.startsWith("/")) {
                    relativize(outputFile.parentFile ?: destDir, target)
                } else entry.linkName
                outputFile.delete()
                var linked = false
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        Os.symlink(linkText, outputFile.absolutePath)
                        // exists() follows the link: a dangling target (tar
                        // order puts links before their targets) reads false
                        // and used to spawn a bogus ".symlink" text file.
                        linked = isSymlink(outputFile)
                    }
                } catch (_: Exception) {
                }
                if (!linked) {
                    File(outputFile.path + ".symlink").writeText(linkText)
                }
                // A new symlink can change how cached dir paths resolve
                // (e.g. "bin" becoming a link). Drop cached resolutions at
                // and below it so the next check re-resolves from disk.
                val prefix = outputFile.path
                canonicalDirCache.keys.removeAll { it == prefix || it.startsWith("$prefix${File.separator}") }
                createdFiles.remove(prefix)
            } else if (entry.isLink) {
                // Hardlink: link to the already-extracted target instead of
                // writing a 0-byte file (tar hardlink entries carry no data).
                // The target name lives in the same namespace as entry names,
                // so strip the top-level prefix exactly like they are.
                var linkName = entry.linkName
                if (topLevelDir != null && linkName.startsWith(topLevelDir)) {
                    linkName = linkName.substring(topLevelDir.length)
                }
                val target = File(destDir, linkName.removePrefix("/")).absoluteFile.normalize()
                if (!isWithin(target.path, safeDestPath)) continue
                if (!target.exists()) {
                    // Target arrives later in the tar — retry after the loop
                    // instead of dropping the link (busybox-style archives).
                    pendingLinks += outputFile to target
                    continue
                }
                linkOrCopy(target, outputFile, entry.mode)
                createdFiles.remove(outputFile.path)
            } else {
                // Never write through a symlink planted by an earlier entry
                // or left over in the destination. Files created by this run
                // are known-regular and skip the lstat.
                if (outputFile.path !in createdFiles && isSymlink(outputFile)) continue
                outputFile.outputStream().use { out -> tarIn.copyTo(out) }
                createdFiles.add(outputFile.path)
                applyMode(outputFile, entry.mode)
            }

            if (consumed - lastReport > totalSize / 100) {
                lastReport = consumed
                onProgress((consumed.toFloat() / totalSize).coerceIn(0f, 1f))
            }
        }
        // Deferred hardlinks: the target may have been extracted after the
        // link entry. Re-check containment on the real path before linking.
        for ((link, target) in pendingLinks) {
            currentCoroutineContext().ensureActive()
            if (!target.exists()) continue
            if (!isWithin(target.canonicalPath, canonicalDest)) continue
            val parent = link.parentFile
            if (parent != null && !isWithin(parent.canonicalPath, canonicalDest)) continue
            link.delete()
            linkOrCopy(target, link, mode = 0)
        }
        onProgress(1f)
    }

    /** Hardlink with copy fallback; never writes through a planted symlink. */
    private fun linkOrCopy(target: File, link: File, mode: Int) {
        var linked = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                Os.link(target.absolutePath, link.absolutePath)
                // A hardlink to a dangling symlink is valid; exists() would
                // read false and copy through the broken link.
                linked = link.exists() || isSymlink(link)
            }
        } catch (_: Exception) {
        }
        if (!linked) {
            // Linking can fail on some filesystems — fall back to copy.
            target.inputStream().use { input ->
                link.outputStream().use { out -> input.copyTo(out) }
            }
            applyMode(link, mode)
        }
    }

    private fun isWithin(path: String, dirPath: String): Boolean =
        path == dirPath || path.startsWith("$dirPath${File.separator}")

    /** Relative path from [fromDir] to [to], both absolute & normalized. */
    private fun relativize(fromDir: File, to: File): String {
        val fromParts = fromDir.absolutePath.split(File.separator).filter { it.isNotEmpty() }
        val toParts = to.absolutePath.split(File.separator).filter { it.isNotEmpty() }
        var common = 0
        while (common < fromParts.size && common < toParts.size &&
            fromParts[common] == toParts[common]
        ) common++
        val ups = List(fromParts.size - common) { ".." }
        val downs = toParts.subList(common, toParts.size)
        return (ups + downs).joinToString(File.separator).ifEmpty { "." }
    }

    private fun isSymlink(file: File): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            android.system.Os.lstat(file.absolutePath).st_mode and
                android.system.OsConstants.S_IFMT == android.system.OsConstants.S_IFLNK
        } else {
            // Pre-API-21 fallback: compare against the resolved parent —
            // comparing the whole path misfires when the dest dir sits
            // behind a symlinked prefix (e.g. macOS /var → /private/var).
            val parent = file.parentFile ?: return false
            file.canonicalPath != File(parent.canonicalFile, file.name).path
        }
    } catch (_: Exception) {
        false // lstat fails with ENOENT when the file doesn't exist yet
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
