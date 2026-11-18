package dev.pocketlinux.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class Installer private constructor(private val context: Context) {

    sealed class Progress {
        data class Downloading(
            val fraction: Float,
            val speedBps: Long,
            val downloaded: Long = 0L,
            val total: Long = 0L
        ) : Progress()
        data object Verifying : Progress()
        data class Extracting(val fraction: Float) : Progress()
        data object Configuring : Progress()
    }

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    @Volatile private var activeJob: Job? = null

    fun cancel() {
        activeJob?.cancel()
        _progress.value = null
    }

    suspend fun install(entry: CatalogEntry): Result<InstalledSystem> = withContext(Dispatchers.IO) {
        try {
            installInner(entry)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        }
    }

    private suspend fun installInner(entry: CatalogEntry): Result<InstalledSystem> = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext().job
        activeJob = job
        try {
            val downloader = Downloader(AppSettings.okHttpClient(context))
            val archiveFile = File(Config.getDownloadsDir(context), entry.archive)
            val mirrors = AppSettings.downloadMirrors(context)

            _progress.value = Progress.Downloading(0f, 0L)
            // Integrity is mandatory: if the checksum can't be fetched or
            // parsed, fail instead of silently installing unverified bytes.
            val shaText = downloader.fetchText(entry.sha256Urls(mirrors))
                ?: return@withContext Result.failure(
                    Exception("Cannot fetch checksum for ${entry.archive} — check network and retry")
                )
            val expectedSha = Downloader.parseSha256Text(shaText)
                ?: return@withContext Result.failure(
                    Exception("Invalid checksum file for ${entry.archive}")
                )

            val downloadResult = downloader.download(
                urls = entry.downloadUrls(mirrors),
                destFile = archiveFile,
                expectedSha256 = expectedSha,
                onProgress = { downloaded, total, speed ->
                    if (total > 0) {
                        _progress.value = Progress.Downloading(
                            (downloaded.toFloat() / total).coerceIn(0f, 1f),
                            speed, downloaded, total
                        )
                    }
                }
            )
            downloadResult.getOrElse { return@withContext Result.failure(it) }

            val systemId = UUID.randomUUID().toString()
            val rootfsDir = Config.getSystemRootfs(context, systemId)
            rootfsDir.parentFile?.mkdirs()

            try {
                // Extracted rootfs is several times the archive size; make
                // sure there is room before writing anything.
                // Failures must THROW, not return@withContext: an early
                // return skips the catch-block cleanup below and leaves a
                // multi-GB unregistered rootfs behind.
                requireFreeSpace(rootfsDir, archiveFile.length() * 4)
                    .getOrElse { throw it }

                _progress.value = Progress.Extracting(0f)
                Extractor.extract(archiveFile, rootfsDir) { fraction ->
                    _progress.value = Progress.Extracting(fraction)
                }.getOrElse { throw it }

                if (!File(rootfsDir, "bin/sh").exists()) {
                    throw Exception("Extracted rootfs is not a valid Linux system")
                }

                _progress.value = Progress.Configuring
                RootfsSetup.configure(rootfsDir, entry)

                val system = InstalledSystem(
                    id = systemId,
                    catalogId = entry.id,
                    name = entry.name,
                    desktop = entry.desktop,
                    sizeBytes = rootfsDir.walkBottomUp().filter { it.isFile }.sumOf { it.length() },
                    installedAt = System.currentTimeMillis(),
                    lastUsedAt = System.currentTimeMillis()
                )
                Registry.get(context).add(system)

                archiveFile.delete()
                Result.success(system)
            } catch (e: kotlinx.coroutines.CancellationException) {
                rootfsDir.deleteRecursively()
                throw e
            } catch (e: Throwable) {
                // Any failure past this point must not leave an unregistered
                // (or half-configured) rootfs behind.
                rootfsDir.deleteRecursively()
                Result.failure(e)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            if (activeJob === job) {
                activeJob = null
                _progress.value = null
            }
        }
    }

    private fun requireFreeSpace(dir: File, needed: Long): Result<Unit> = try {
        val probe = generateSequence(dir) { it.parentFile }.firstOrNull { it.exists() } ?: dir
        val avail = android.os.StatFs(probe.absolutePath).availableBytes
        if (avail < needed) {
            Result.failure(
                Exception("Not enough storage: need ~${needed / 1_000_000} MB, have ${avail / 1_000_000} MB")
            )
        } else Result.success(Unit)
    } catch (_: Throwable) {
        Result.success(Unit) // can't measure — let the operation try anyway
    }

    companion object {
        @Volatile private var instance: Installer? = null

        fun get(context: Context): Installer =
            instance ?: synchronized(this) {
                instance ?: Installer(context.applicationContext).also { instance = it }
            }
    }
}
