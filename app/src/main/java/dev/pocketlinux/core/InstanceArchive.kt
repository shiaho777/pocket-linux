package dev.pocketlinux.core

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.StatFs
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
    private const val ORPHAN_GRACE_MS = 24L * 60 * 60 * 1000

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
            // zstd on a rootfs typically lands ~20-25% of apparent size; a
            // quarter is a conservative floor, not a guarantee.
            requireSpace(
                Config.getSystemsDir(context), system.sizeBytes / 4
            ).getOrElse { return@withContext Result.failure(it) }
            val dir = snapshotsDir(context, system.id).apply { mkdirs() }
            val safe = uniqueSnapshotName(
                existing = dir.list()?.toSet() ?: emptySet(),
                base = name
            )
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
        val snap = File(snapshotsDir(context, system.id), "$name.tar.zst")
        if (!snap.exists()) return@withContext Result.failure(
            Exception("snapshot not found: $name")
        )
        val rootfs = Config.getSystemRootfs(context, system.id)
        val backup = File(rootfs.parentFile, "rootfs.prev")
        try {
            // The extracted tree must coexist with the held-aside backup.
            requireSpace(
                Config.getSystemsDir(context), system.sizeBytes
            ).getOrElse { return@withContext Result.failure(it) }
            // Swap, don't delete: the live rootfs moves aside in one rename so a
            // failed extract (e.g. ENOSPC mid-stream) rolls back intact instead
            // of leaving a half-written rootfs.
            backup.deleteRecursively()
            if (rootfs.exists() && !rootfs.renameTo(backup)) {
                return@withContext Result.failure(Exception("cannot stage current rootfs"))
            }
            rootfs.mkdirs()
            Extractor.extract(snap, rootfs, onProgress).fold(
                onSuccess = {
                    backup.deleteRecursively()
                    Result.success(Unit)
                },
                onFailure = { e ->
                    rootfs.deleteRecursively()
                    if (backup.exists() && !backup.renameTo(rootfs)) {
                        Result.failure(
                            Exception("restore failed (${e.message}) and rollback failed — data kept at ${backup.name}", e)
                        )
                    } else Result.failure(e)
                }
            ).also { res ->
                if (res.isSuccess) {
                    Registry.get(context).update(
                        system.copy(sizeBytes = dirSize(rootfs))
                    )
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            rootfs.deleteRecursively()
            if (backup.exists() && !backup.renameTo(rootfs)) {
                android.util.Log.e("InstanceArchive", "rollback rename failed; data kept at ${backup.absolutePath}")
            }
            throw e
        } catch (e: Throwable) {
            rootfs.deleteRecursively()
            if (backup.exists() && !backup.renameTo(rootfs)) {
                return@withContext Result.failure(
                    Exception("restore failed (${e.message}) and rollback failed — data kept at ${backup.name}", e)
                )
            }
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

            try {
                Extractor.extract(buffered, format, rootfsDir, size, onProgress).getOrElse {
                    return@withContext Result.failure(it)
                }

                if (!File(rootfsDir, "bin/sh").exists()) {
                    return@withContext Result.failure(
                        Exception("archive is not a PocketLinux instance")
                    )
                }

                val manifest = readManifest(rootfsDir)
                val catalogId = manifest?.optString("catalogId")?.ifBlank { null }
                val desktop = manifest?.optString("desktop")?.ifBlank { null }
                    ?: detectDesktop(rootfsDir)
                val name = manifest?.optString("name")?.ifBlank { null } ?: fallbackName

                // Ensure the runtime entry point exists — for foreign archives
                // (plain distro tarballs) this is what makes them bootable at all.
                runCatching {
                    RootfsSetup.configure(
                        rootfsDir,
                        CatalogEntry(
                            id = catalogId ?: "imported",
                            name = name,
                            distro = catalogId?.substringBefore("-") ?: "imported",
                            desktop = desktop,
                            archive = ""
                        )
                    )
                }

                val system = InstalledSystem(
                    id = systemId,
                    catalogId = catalogId ?: "imported",
                    name = name,
                    desktop = desktop,
                    sizeBytes = dirSize(rootfsDir),
                    installedAt = System.currentTimeMillis(),
                    lastUsedAt = System.currentTimeMillis()
                )
                Registry.get(context).add(system)
                // A rootfs without a desktop session binary can't boot a desktop —
                // default its launch mode to console so tapping it works.
                if (desktop == "shell") {
                    InstanceConfigStore.save(
                        context, systemId,
                        InstanceConfig(startupMode = InstanceConfig.STARTUP_SHELL)
                    )
                }
                Result.success(system)
            } catch (e: kotlinx.coroutines.CancellationException) {
                rootfsDir.parentFile?.deleteRecursively()
                throw e
            } catch (e: Throwable) {
                rootfsDir.parentFile?.deleteRecursively()
                Result.failure(e)
            }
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
            requireSpace(
                Config.getSystemsDir(context), system.sizeBytes
            ).getOrElse { return@withContext Result.failure(it) }
            val newId = UUID.randomUUID().toString()
            val dst = Config.getSystemRootfs(context, newId)
            dst.parentFile?.mkdirs()
            try {
                val total = src.walkBottomUp().filter { it.isFile }.sumOf { it.length() }.coerceAtLeast(1)
                var done = 0L
                copyTree(src, dst, total, onProgress = { done += it; onProgress(done.toFloat() / total) })

                val clone = system.copy(
                    id = newId,
                    name = "${system.name} (copy)",
                    sizeBytes = dirSize(dst),
                    installedAt = System.currentTimeMillis(),
                    lastUsedAt = System.currentTimeMillis()
                )
                Registry.get(context).add(clone)
                Result.success(clone)
            } catch (e: kotlinx.coroutines.CancellationException) {
                dst.parentFile?.deleteRecursively()
                throw e
            } catch (e: Throwable) {
                // A failed clone must not leave an unregistered multi-GB tree.
                dst.parentFile?.deleteRecursively()
                Result.failure(e)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    // ---- housekeeping / pure helpers ----

    /** Delete crash leftovers: staging dirs from interrupted restores/imports,
     *  plus stale unregistered system dirs (failed installs from before the
     *  cleanup fixes). A 24h grace period protects installs still in flight —
     *  this runs on every home-screen entry, and a live install's rootfs is
     *  not registered until it completes. */
    fun sweepOrphans(context: Context) {
        val registered = Registry.get(context).systems.value.map { it.id }.toHashSet()
        val now = System.currentTimeMillis()
        Config.getSystemsDir(context).listFiles()?.forEach { sysDir ->
            // rootfs.prev is the rollback backup of an in-flight restore —
            // deleting it unconditionally (this runs on every home entry)
            // destroys the user's data if the restore then fails. Same 24h
            // grace as unregistered dirs: a live restore finishes or rolls
            // back long before it expires.
            listOf("rootfs.prev", "rootfs.new").forEach { name ->
                val staging = File(sysDir, name)
                if (staging.exists() && now - staging.lastModified() > ORPHAN_GRACE_MS) {
                    staging.deleteRecursively()
                }
            }
            if (sysDir.isDirectory && sysDir.name !in registered) {
                val rootfs = File(sysDir, "rootfs")
                val newest = maxOf(sysDir.lastModified(), rootfs.lastModified())
                if (now - newest > ORPHAN_GRACE_MS) {
                    sysDir.deleteRecursively()
                }
            }
        }
    }

    /** Real on-disk size — the registry's sizeBytes is bookkeeping that drifts
     *  after restores/clones; this is the truth. */
    fun dirSize(dir: File): Long =
        dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    /** Pure: sanitize a display name into a safe archive/snapshot filename. */
    fun sanitizeName(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._\\- ]"), "_")
            .trim().trim('_', '.')
            .ifBlank { "system" }

    /** Pure: pick a snapshot name that doesn't collide; appends -2, -3… */
    fun uniqueSnapshotName(existing: Set<String>, base: String): String {
        val b = sanitizeName(base)
        if ("$b.tar.zst" !in existing) return b
        var i = 2
        while ("$b-$i.tar.zst" in existing) i++
        return "$b-$i"
    }

    private fun requireSpace(dir: File, needed: Long): Result<Unit> = try {
        val avail = StatFs(dir.absolutePath).availableBytes
        if (avail < needed) {
            Result.failure(
                Exception("not enough storage: need ~${needed / 1_000_000} MB, have ${avail / 1_000_000} MB")
            )
        } else Result.success(Unit)
    } catch (_: Throwable) {
        Result.success(Unit) // can't measure — let the operation try anyway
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

    /** Guess the desktop environment of a foreign rootfs by probing for its
     *  session binary — drives which start-desktop.sh branch gets written. */
    private fun detectDesktop(rootfsDir: File): String = when {
        File(rootfsDir, "usr/bin/startlxqt").exists() -> "lxqt"
        File(rootfsDir, "usr/bin/xfce4-session").exists() -> "xfce"
        else -> "shell"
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
