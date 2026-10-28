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
        data class Downloading(val fraction: Float, val speedBps: Long) : Progress()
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
        var rootfsDir: File? = null
        var registered = false
        try {
            val downloader = Downloader()
            val archiveFile = File(Config.getDownloadsDir(context), entry.archive)

            _progress.value = Progress.Downloading(0f, 0L)
            val expectedSha = downloader.fetchText(entry.sha256Url)?.let { shaText ->
                Downloader.parseSha256Text(shaText)
            }
            if (expectedSha == null) {
                return@withContext Result.failure(
                    Exception(context.getString(dev.pocketlinux.R.string.install_checksum_missing))
                )
            }

            val downloadResult = downloader.download(
                url = entry.downloadUrl,
                destFile = archiveFile,
                expectedSha256 = expectedSha,
                onProgress = { downloaded, total, speed ->
                    if (total > 0) {
                        _progress.value = Progress.Downloading(
                            (downloaded.toFloat() / total).coerceIn(0f, 1f),
                            speed
                        )
                    }
                }
            )
            downloadResult.getOrElse { return@withContext Result.failure(it) }

            _progress.value = Progress.Verifying

            val systemId = UUID.randomUUID().toString()
            val systemRoot = Config.getSystemRootfs(context, systemId)
            rootfsDir = systemRoot
            systemRoot.parentFile?.mkdirs()

            _progress.value = Progress.Extracting(0f)
            Extractor.extract(archiveFile, systemRoot) { fraction ->
                _progress.value = Progress.Extracting(fraction)
            }.getOrThrow()

            if (!File(systemRoot, "bin/sh").exists()) {
                error("Extracted rootfs is not a valid Linux system")
            }

            _progress.value = Progress.Configuring
            RootfsSetup.configure(systemRoot, entry)

            archiveFile.delete()

            val system = InstalledSystem(
                id = systemId,
                catalogId = entry.id,
                name = entry.name,
                desktop = entry.desktop,
                sizeBytes = systemRoot.walkBottomUp().filter { it.isFile }.sumOf { it.length() },
                installedAt = System.currentTimeMillis(),
                lastUsedAt = System.currentTimeMillis()
            )
            Registry.get(context).add(system)
            registered = true

            Result.success(system)
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (!registered) discardPartial(rootfsDir)
            throw e
        } catch (e: Exception) {
            if (!registered) discardPartial(rootfsDir)
            Result.failure(e)
        } finally {
            if (activeJob === job) {
                activeJob = null
                _progress.value = null
            }
        }
    }

    private fun discardPartial(rootfsDir: File?) {
        rootfsDir?.parentFile?.deleteRecursively()
    }

    companion object {
        @Volatile private var instance: Installer? = null

        fun get(context: Context): Installer =
            instance ?: synchronized(this) {
                instance ?: Installer(context.applicationContext).also { instance = it }
            }
    }
}
