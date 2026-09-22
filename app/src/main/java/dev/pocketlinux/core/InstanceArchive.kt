package dev.pocketlinux.core

import android.content.Context
import android.net.Uri
import android.os.Build
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Instance persistence layer: named snapshots (rollback points), whole-instance
 * export/import (.tar.zst), and clone. All archives carry entries under a
 * "rootfs/" top-level prefix — matching the layout Extractor strips — plus an
 * embedded `rootfs/.pocketlinux-manifest.json` so imports can self-describe.
 */
object InstanceArchive {

    private const val TOP = "rootfs"
    private const val MANIFEST = ".pocketlinux-manifest.json"

    data class Snapshot(
        val name: String,
        val file: File,
        val sizeBytes: Long,
        val createdAt: Long
    )

    // ---- snapshot storage ----

    fun snapshotsDir(context: Context, systemId: String): File =
        File(Config.getSystemDir(context, systemId), "snapshots")

    fun listSnapshots(context: Context, systemId: String): List<Snapshot> =
        snapshotsDir(context, systemId).listFiles()
            ?.filter { it.name.endsWith(".tar.zst") }
            ?.map {
                Snapshot(
                    name = it.name.removeSuffix(".tar.zst"),
                    file = it,
                    sizeBytes = it.length(),
                    createdAt = it.lastModified()
                )
            }
            ?.sortedByDescending { it.createdAt }
            ?: emptyList()

    fun deleteSnapshot(context: Context, systemId: String, name: String) {
        File(snapshotsDir(context, systemId), "$name.tar.zst").delete()
    }

    suspend fun createSnapshot(
        context: Context,
        system: InstalledSystem,
        name: String,
        onProgress: (Float) -> Unit = {}
    ): Result<Snapshot> = withContext(Dispatchers.IO) {
        try {
            val dir = snapshotsDir(context, system.id).apply { mkdirs() }
            val safe = name.replace(Regex("[^A-Za-z0-9._\\- ]"), "_").trim().ifBlank { "snap" }
            val out = File(dir, "$safe.tar.zst")
            writeRootfsArchive(
                context, system, out.outputStream().buffered(), onProgress
            ).getOrElse { return@withContext Result.failure(it) }
            Result.success(Snapshot(safe, out, out.length(), out.lastModified()))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun restoreSnapshot(
        context: Context,
        system: InstalledSystem,
        name: String,
        onProgress: (Float) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val snap = File(snapshotsDir(context, system.id), "$name.tar.zst")
            if (!snap.exists()) return@withContext Result.failure(
                Exception("snapshot not found: $name")
            )
            val rootfs = Config.getSystemRootfs(context, system.id)
            rootfs.deleteRecursively()
            rootfs.mkdirs()
            Extractor.extract(snap, rootfs, onProgress).getOrElse {
                return@withContext Result.failure(it)
            }
            Result.success(Unit)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    // ---- export / import ----

    suspend fun exportInstance(
        context: Context,
        system: InstalledSystem,
        out: OutputStream,
        onProgress: (Float) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            writeRootfsArchive(context, system, out.buffered(), onProgress)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun importInstance(
        context: Context,
        uri: Uri,
        fallbackName: String,
        onProgress: (Float) -> Unit = {}
    ): Result<InstalledSystem> = withContext(Dispatchers.IO) {
        try {
            val resolver = context.contentResolver
            val size = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
            val input = resolver.openInputStream(uri)
                ?: return@withContext Result.failure(Exception("cannot open import source"))
            val buffered = BufferedInputStream(input)
            val format = Extractor.sniffFormat(buffered)

            val systemId = UUID.randomUUID().toString()
            val rootfsDir = Config.getSystemRootfs(context, systemId)
            rootfsDir.parentFile?.mkdirs()

            Extractor.extract(buffered, format, rootfsDir, size, onProgress).getOrElse {
                rootfsDir.parentFile?.deleteRecursively()
                return@withContext Result.failure(it)
            }

            if (!File(rootfsDir, "bin/sh").exists()) {
                rootfsDir.parentFile?.deleteRecursively()
                return@withContext Result.failure(
                    Exception("archive is not a PocketLinux instance")
                )
            }

            val manifest = readManifest(rootfsDir)
            val catalogId = manifest?.optString("catalogId")?.ifBlank { null }
            val desktop = manifest?.optString("desktop")?.ifBlank { null }
            val name = manifest?.optString("name")?.ifBlank { null } ?: fallbackName

            // Ensure the runtime entry point exists for foreign archives.
            if (catalogId != null) {
                runCatching {
                    RootfsSetup.configure(
                        rootfsDir,
                        CatalogEntry(
                            id = catalogId,
                            name = name,
                            distro = catalogId.substringBefore("-"),
                            desktop = desktop ?: "xfce",
                            archive = ""
                        )
                    )
                }
            }

            val system = InstalledSystem(
                id = systemId,
                catalogId = catalogId ?: "imported",
                name = name,
                desktop = desktop ?: "custom",
                sizeBytes = rootfsDir.walkBottomUp().filter { it.isFile }.sumOf { it.length() },
                installedAt = System.currentTimeMillis(),
                lastUsedAt = System.currentTimeMillis()
            )
            Registry.get(context).add(system)
            Result.success(system)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    // ---- clone ----

    suspend fun cloneInstance(
        context: Context,
        system: InstalledSystem,
        onProgress: (Float) -> Unit = {}
    ): Result<InstalledSystem> = withContext(Dispatchers.IO) {
        try {
            val src = Config.getSystemRootfs(context, system.id)
            if (!src.isDirectory) return@withContext Result.failure(
                Exception("source instance missing")
            )
            val newId = UUID.randomUUID().toString()
            val dst = Config.getSystemRootfs(context, newId)
            dst.parentFile?.mkdirs()
            val total = src.walkBottomUp().filter { it.isFile }.sumOf { it.length() }.coerceAtLeast(1)
            var done = 0L
            copyTree(src, dst, total, onProgress = { done += it; onProgress(done.toFloat() / total) })

            val clone = system.copy(
                id = newId,
                name = "${system.name} (copy)",
                installedAt = System.currentTimeMillis(),
                lastUsedAt = System.currentTimeMillis()
            )
            Registry.get(context).add(clone)
            Result.success(clone)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    // ---- tar writing ----

    private fun writeRootfsArchive(
        context: Context,
        system: InstalledSystem,
        out: OutputStream,
        onProgress: (Float) -> Unit
    ): Result<Unit> {
        val rootfs = Config.getSystemRootfs(context, system.id)
        if (!rootfs.isDirectory) return Result.failure(Exception("instance rootfs missing"))

        val total = rootfs.walkBottomUp().filter { it.isFile }.sumOf { it.length() }.coerceAtLeast(1)
        var written = 0L
        var lastReport = 0L

        ZstdCompressorOutputStream(BufferedOutputStream(out, 1 shl 20), 3).use { zstd ->
            TarArchiveOutputStream(zstd).apply {
                setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
            }.use { tar ->
                // Manifest first so imports can self-describe name/desktop.
                val manifest = JSONObject()
                    .put("format", 1)
                    .put("name", system.name)
                    .put("catalogId", system.catalogId)
                    .put("desktop", system.desktop)
                    .put("exportedAt", System.currentTimeMillis())
                    .toString().toByteArray()
                val manifestEntry = TarArchiveEntry("$TOP/$MANIFEST")
                manifestEntry.size = manifest.size.toLong()
                manifestEntry.mode = 0b110100000
                tar.putArchiveEntry(manifestEntry)
                tar.write(manifest)
                tar.closeArchiveEntry()

                rootfs.walkTopDown().forEach { f ->
                    val rel = f.relativeTo(rootfs).path
                    if (rel.isEmpty()) return@forEach
                    val entryName = "$TOP/$rel"
                    val st = try { Os.stat(f.absolutePath) } catch (_: Throwable) { null }
                    val mode = st?.let { it.st_mode and 0xFFF } ?: 0b110100000

                    val entry = when {
                        f.isDirectory -> TarArchiveEntry("$entryName/").apply { this.mode = mode }
                        isSymlink(f) -> TarArchiveEntry(entryName, TarArchiveEntry.LF_SYMLINK).apply {
                            this.mode = mode
                            linkName = try {
                                Os.readlink(f.absolutePath)
                            } catch (_: Throwable) {
                                f.canonicalFile.name
                            }
                        }
                        else -> TarArchiveEntry(entryName).apply {
                            this.mode = mode
                            size = f.length()
                        }
                    }
                    tar.putArchiveEntry(entry)
                    if (f.isFile && !isSymlink(f)) {
                        f.inputStream().use { input ->
                            val buf = ByteArray(1 shl 20)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                tar.write(buf, 0, n)
                                written += n
                                if (written - lastReport > total / 200) {
                                    lastReport = written
                                    onProgress((written.toFloat() / total).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                    tar.closeArchiveEntry()
                }
            }
        }
        onProgress(1f)
        return Result.success(Unit)
    }

    private fun isSymlink(f: File): Boolean =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                java.nio.file.Files.isSymbolicLink(f.toPath())
            } else {
                f.absolutePath != f.canonicalPath && f.absolutePath != File(f.parent, f.name).canonicalPath
            }
        } catch (_: Throwable) {
            false
        }

    private fun readManifest(rootfsDir: File): JSONObject? = try {
        val f = File(rootfsDir, MANIFEST)
        if (f.exists()) JSONObject(f.readText()) else null
    } catch (_: Throwable) {
        null
    }

    // ---- raw tree copy (clone) ----

    private suspend fun copyTree(
        src: File,
        dst: File,
        total: Long,
        onProgress: (Long) -> Unit
    ) {
        src.walkTopDown().forEach { f ->
            currentCoroutineContext().ensureActive()
            val rel = f.relativeTo(src).path
            if (rel.isEmpty()) return@forEach
            val out = File(dst, rel)
            val st = try { Os.stat(f.absolutePath) } catch (_: Throwable) { null }
            val mode = st?.let { it.st_mode and 0xFFF } ?: 0b110100000
            when {
                f.isDirectory -> {
                    out.mkdirs()
                    runCatching { Os.chmod(out.absolutePath, mode) }
                }
                isSymlink(f) -> {
                    out.delete()
                    runCatching {
                        Os.symlink(Os.readlink(f.absolutePath), out.absolutePath)
                    }
                }
                else -> {
                    out.parentFile?.mkdirs()
                    f.inputStream().use { input ->
                        out.outputStream().use { o ->
                            val buf = ByteArray(1 shl 20)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                o.write(buf, 0, n)
                                onProgress(n.toLong())
                            }
                        }
                    }
                    runCatching { Os.chmod(out.absolutePath, mode) }
                }
            }
        }
    }
}
