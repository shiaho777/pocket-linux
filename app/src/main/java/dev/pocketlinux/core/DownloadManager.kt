package dev.pocketlinux.core

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.*
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * Download manager with resume support and progress tracking
 */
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

    /**
     * Download a file with resume support
     */
    suspend fun download(
        url: String,
        destFile: File,
        expectedSize: Long = -1,
        expectedSha256: String? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        currentJob = currentCoroutineContext()[Job]
        try {
            _downloadState.value = DownloadState.Preparing

            // Create parent directory if needed
            destFile.parentFile?.mkdirs()

            // Check if partial download exists
            val existingSize = if (destFile.exists()) destFile.length() else 0L

            // Build request with range header for resume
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
                // Calculate total size
                val contentLength = body.contentLength()
                val totalSize = if (response.code == 206) {
                    // Partial content - get full size from Content-Range header
                    response.header("Content-Range")?.let { range ->
                        range.substringAfter("/").toLongOrNull()
                    } ?: (existingSize + contentLength)
                } else {
                    contentLength
                }

                // Download with progress
                RandomAccessFile(destFile, "rw").use { raf ->
                    if (response.code == 206 && existingSize > 0) {
                        raf.seek(existingSize)
                    } else {
                        raf.setLength(0) // Start fresh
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
                            downloaded += bytesRead

                            // Update progress (throttle to avoid too many updates)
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

                            // Check for cancellation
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

                // Verify checksum if provided
                if (expectedSha256 != null) {
                    _downloadState.value = DownloadState.Verifying
                    val actualSha256 = calculateSha256(destFile)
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

    /**
     * Cancel current download
     */
    fun cancel() {
        currentCall?.cancel()
        currentJob?.cancel()
        _downloadState.value = DownloadState.Cancelled
    }

    /**
     * Calculate SHA256 checksum of a file
     */
    private fun calculateSha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } != -1) {
                digest.update(buffer, 0, bytesRead)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * Download state
 */
sealed class DownloadState {
    data object Idle : DownloadState()
    data object Preparing : DownloadState()
    
    data class Downloading(
        val downloaded: Long,
        val total: Long,
        val speed: Long // bytes per second
    ) : DownloadState() {
        val progress: Float get() = if (total > 0) downloaded.toFloat() / total else 0f
    }
    
    data object Verifying : DownloadState()
    data class Completed(val file: File) : DownloadState()
    data class Error(val message: String) : DownloadState()
    data object Cancelled : DownloadState()
}
