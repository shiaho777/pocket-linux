package dev.pocketlinux.core

import android.content.Context
import android.net.Uri

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

class MacosImport private constructor(private val context: Context) {

    sealed class Progress {
        data object Copying : Progress()
        data class Validating(val detail: String) : Progress()
        data object Registering : Progress()
    }

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    @Volatile private var activeJob: Job? = null

    fun cancel() {
        activeJob?.cancel()
        _progress.value = null
    }

    suspend fun import(kernelcacheUri: Uri, name: String): Result<InstalledSystem> =
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext().job
            activeJob = job
            val systemId = UUID.randomUUID().toString()
            val dir = Config.getSystemDir(context, systemId)
            try {
                _progress.value = Progress.Copying
                dir.parentFile?.mkdirs()
                val dest = File(dir, KERNELCACHE_NAME)
                try {
                    context.contentResolver.openInputStream(kernelcacheUri)?.use { input ->
                        dest.outputStream().use { output ->
                            input.copyTo(output, Config.DOWNLOAD_BUFFER_SIZE)
                        }
                    } ?: run {
                        dir.deleteRecursively()
                        return@withContext Result.failure(Exception("Cannot read selected file"))
                    }
                } catch (e: Exception) {
                    dir.deleteRecursively()
                    return@withContext Result.failure(e)
                }

                _progress.value = Progress.Validating("IM4P/krnl")
                if (!containsIm4pMagic(dest)) {
                    dest.delete()
                    dir.deleteRecursively()
                    return@withContext Result.failure(
                        Exception("Not a kernelcache file (IM4P signature not found)")
                    )
                }
                _progress.value = Progress.Registering
                val rootVol = File(dir, ROOT_VOLUME_NAME)
                if (!rootVol.exists()) {
                    RandomAccessFile(rootVol, "rw").use { raf ->
                        raf.setLength(DEFAULT_ROOT_MB.toLong() * 1024 * 1024)
                    }
                }
                val system = InstalledSystem(
                    id = systemId,
                    catalogId = CATALOG_ID,
                    name = name.ifBlank { DEFAULT_NAME },
                    desktop = DESKTOP_TAG,
                    sizeBytes = dest.length(),
                    installedAt = System.currentTimeMillis(),
                    lastUsedAt = System.currentTimeMillis(),
                    backend = InstalledSystem.BACKEND_VM
                )
                Registry.get(context).add(system)
                Result.success(system)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // The copy loop doesn't poll cancellation, so it can land
                // here after the kernelcache was written — clean it up like
                // the failure paths do instead of leaving the dir behind.
                runCatching { dir.deleteRecursively() }
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                if (activeJob === job) {
                    activeJob = null
                    _progress.value = null
                }
            }
        }

    private fun containsIm4pMagic(file: File): Boolean {
        val scanLen = minOf(file.length(), 64L * 1024 * 1024)
        val buffer = ByteArray(1024 * 1024)
        val target = intArrayOf(0x49, 0x4D, 0x34, 0x50)
        var carry = ByteArray(0)
        file.inputStream().use { input ->
            var read = 0L
            while (read < scanLen) {
                val n = input.read(buffer)
                if (n == -1) break
                val chunk = carry + buffer.copyOf(n)
                var i = 0
                while (i + 4 <= chunk.size) {
                    if (chunk[i] == target[0].toByte() &&
                        chunk[i + 1] == target[1].toByte() &&
                        chunk[i + 2] == target[2].toByte() &&
                        chunk[i + 3] == target[3].toByte()
                    ) return true
                    i++
                }
                carry = chunk.takeLast(3).toByteArray()
                read += n
            }
        }
        return false
    }

    companion object {
        const val CATALOG_ID = "macos-import"
        const val DESKTOP_TAG = "darwin"
        const val KERNELCACHE_NAME = "kernelcache"
        const val ROOT_VOLUME_NAME = "root.img"
        const val DEFAULT_NAME = "macOS (ARM64)"
        const val DEFAULT_ROOT_MB = 4096

        @Volatile private var instance: MacosImport? = null

        fun get(context: Context): MacosImport =
            instance ?: synchronized(this) {
                instance ?: MacosImport(context.applicationContext).also { instance = it }
            }
    }
}
