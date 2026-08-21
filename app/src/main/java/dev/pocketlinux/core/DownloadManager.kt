package dev.pocketlinux.core

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.*
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

class DownloadManager(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()

    private var currentJob: Job? = null
    private var currentCall: Call? = null

    suspend fun download(
        url: String,
        destFile: File,
        expectedSize: Long = -1,
        expectedSha256: String? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        currentJob = currentCoroutineContext()[Job]
        try {
            _downloadState.value = DownloadState.Preparing

            destFile.parentFile?.mkdirs()

            val existingSize = if (destFile.exists()) destFile.length() else 0L

            val requestBuilder = Request.Builder().url(url)
            if (existingSize > 0) {
                requestBuilder.addHeader("Range", "bytes=$existingSize-")
            }

            currentCall = client.newCall(requestBuilder.build())
            val response = currentCall?.execute()
                ?: return@withContext Result.failure(Exception("Failed to create request"))

            if (!response.isSuccessful && response.code != 206) {
                response.close()
                _downloadState.value = DownloadState.Error("HTTP ${response.code}: ${response.message}")
                return@withContext Result.failure(Exception("Download failed: HTTP ${response.code}"))
            }

            val body = response.body ?: run {
                response.close()
                _downloadState.value = DownloadState.Error("Empty response body")
                return@withContext Result.failure(Exception("Empty response body"))
            }

            try {

                val contentLength = body.contentLength()
                val totalSize = if (response.code == 206) {

                    response.header("Content-Range")?.let { range ->
                        range.substringAfter("/").toLongOrNull()
                    } ?: (existingSize + contentLength)
                } else {
                    contentLength
                }

                val inlineDigest: java.security.MessageDigest? =
                    if (expectedSha256 != null && response.code != 206) {
                        java.security.MessageDigest.getInstance("SHA-256")
                    } else null

                RandomAccessFile(destFile, "rw").use { raf ->
                    if (response.code == 206 && existingSize > 0) {
                        raf.seek(existingSize)
                    } else {
                        raf.setLength(0)
                    }

                    val buffer = ByteArray(Config.DOWNLOAD_BUFFER_SIZE)
                    var downloaded = if (response.code == 206) existingSize else 0L

                    _downloadState.value = DownloadState.Downloading(
                        downloaded = downloaded,
                        total = totalSize,
                        speed = 0L
                    )

                    var lastUpdateTime = System.currentTimeMillis()
                    var lastDownloaded = downloaded

                    body.byteStream().use { inputStream ->
                        while (true) {
                            val bytesRead = inputStream.read(buffer)
                            if (bytesRead == -1) break

                            raf.write(buffer, 0, bytesRead)
                            inlineDigest?.update(buffer, 0, bytesRead)
                            downloaded += bytesRead

                            val now = System.currentTimeMillis()
                            if (now - lastUpdateTime >= 100) {
                                val elapsed = (now - lastUpdateTime) / 1000.0
                                val speed = if (elapsed > 0) {
                                    ((downloaded - lastDownloaded) / elapsed).toLong()
                                } else {
                                    0L
                                }

                                _downloadState.value = DownloadState.Downloading(
                                    downloaded = downloaded,
                                    total = totalSize,
                                    speed = speed
                                )

                                lastUpdateTime = now
                                lastDownloaded = downloaded
                            }

                            if (!currentCoroutineContext().isActive) {
                                _downloadState.value = DownloadState.Cancelled
                                return@withContext Result.failure(
                                    CancellationException("Download cancelled")
                                )
                            }
                        }
                    }
                }

                if (expectedSize > 0 && destFile.length() != expectedSize) {
                    _downloadState.value = DownloadState.Error("Downloaded size mismatch")
                    return@withContext Result.failure(Exception("Downloaded size mismatch"))
                }

                if (expectedSha256 != null) {
                    _downloadState.value = DownloadState.Verifying

                    val actualSha256 = if (inlineDigest != null) {
                        inlineDigest.digest().joinToString("") { "%02x".format(it) }
                    } else {
                        calculateSha256(destFile)
                    }
                    if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                        destFile.delete()
                        _downloadState.value = DownloadState.Error("Checksum mismatch")
                        return@withContext Result.failure(Exception("Checksum verification failed"))
                    }
                }

                _downloadState.value = DownloadState.Completed(destFile)
                Result.success(destFile)
            } finally {
                body.close()
                currentCall = null
            }

        } catch (e: Exception) {
            _downloadState.value = DownloadState.Error(e.message ?: "Unknown error")
            Result.failure(e)
        } finally {
            currentJob = null
        }
    }

    fun cancel() {
        currentCall?.cancel()
        currentJob?.cancel()
        _downloadState.value = DownloadState.Cancelled
    }

    private fun calculateSha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(Config.DOWNLOAD_BUFFER_SIZE).use { input ->
            val buffer = ByteArray(Config.DOWNLOAD_BUFFER_SIZE)
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } != -1) {
                digest.update(buffer, 0, bytesRead)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

sealed class DownloadState {
    data object Idle : DownloadState()
    data object Preparing : DownloadState()

    data class Downloading(
        val downloaded: Long,
        val total: Long,
        val speed: Long
    ) : DownloadState() {
        val progress: Float get() = if (total > 0) downloaded.toFloat() / total else 0f
    }

    data object Verifying : DownloadState()
    data class Completed(val file: File) : DownloadState()
    data class Error(val message: String) : DownloadState()
    data object Cancelled : DownloadState()
}
