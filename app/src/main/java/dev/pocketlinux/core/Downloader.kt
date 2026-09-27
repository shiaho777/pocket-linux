package dev.pocketlinux.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class Downloader(client: OkHttpClient? = null) {

    private val client = client ?: OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun download(
        url: String,
        destFile: File,
        expectedSha256: String? = null,
        onProgress: (downloaded: Long, total: Long, speedBps: Long) -> Unit = { _, _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            destFile.parentFile?.mkdirs()
            val existingSize = if (destFile.exists()) destFile.length() else 0L

            // A previous run may have finished the download already — skip the
            // network call entirely (a Range request past EOF gets HTTP 416).
            if (existingSize > 0 && expectedSha256 != null &&
                sha256(destFile).equals(expectedSha256, ignoreCase = true)
            ) {
                onProgress(existingSize, existingSize, 0L)
                return@withContext Result.success(destFile)
            }

            val requestBuilder = Request.Builder().url(url)
            if (existingSize > 0) requestBuilder.addHeader("Range", "bytes=$existingSize-")

            client.newCall(requestBuilder.build()).execute().use { response ->
                if (response.code == 416 && existingSize > 0) {
                    // Offset at/past EOF but sha didn't match: stale leftover —
                    // drop it and take one fresh pass without a Range header.
                    destFile.delete()
                    return@use
                }
                if (!response.isSuccessful && response.code != 206) {
                    return@withContext Result.failure(
                        Exception("HTTP ${response.code}: ${response.message}")
                    )
                }
                val body = response.body
                    ?: return@withContext Result.failure(Exception("Empty response body"))

                val resumed = response.code == 206 && existingSize > 0
                val totalSize = if (resumed) {
                    response.header("Content-Range")?.substringAfter("/")?.toLongOrNull()
                        ?: (existingSize + body.contentLength())
                } else {
                    body.contentLength()
                }

                val inlineDigest = if (expectedSha256 != null && !resumed) {
                    MessageDigest.getInstance("SHA-256")
                } else null

                RandomAccessFile(destFile, "rw").use { raf ->
                    if (resumed) raf.seek(existingSize) else raf.setLength(0)

                    val buffer = ByteArray(Config.DOWNLOAD_BUFFER_SIZE)
                    var downloaded = if (resumed) existingSize else 0L
                    var lastTickAt = System.currentTimeMillis()
                    var lastTickBytes = downloaded
                    onProgress(downloaded, totalSize, 0L)

                    body.byteStream().use { input ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer)
                            if (n == -1) break
                            raf.write(buffer, 0, n)
                            inlineDigest?.update(buffer, 0, n)
                            downloaded += n

                            val now = System.currentTimeMillis()
                            if (now - lastTickAt >= 200) {
                                val seconds = (now - lastTickAt) / 1000.0
                                onProgress(
                                    downloaded,
                                    totalSize,
                                    if (seconds > 0) ((downloaded - lastTickBytes) / seconds).toLong() else 0L
                                )
                                lastTickAt = now
                                lastTickBytes = downloaded
                            }
                        }
                        onProgress(downloaded, totalSize, 0L)
                    }
                }

                if (expectedSha256 != null) {
                    val actual = inlineDigest?.let { hex(it.digest()) } ?: sha256(destFile)
                    if (!actual.equals(expectedSha256, ignoreCase = true)) {
                        destFile.delete()
                        return@withContext Result.failure(Exception("SHA-256 mismatch"))
                    }
                }

                return@withContext Result.success(destFile)
            }

            // Only reachable when the 416 branch dropped a stale partial file.
            return@withContext download(url, destFile, expectedSha256, onProgress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun fetchText(url: String): String? = try {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (response.isSuccessful) response.body?.string() else null
        }
    } catch (_: Exception) {
        null
    }

    companion object {
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered(Config.DOWNLOAD_BUFFER_SIZE).use { input ->
                val buffer = ByteArray(Config.DOWNLOAD_BUFFER_SIZE)
                while (true) {
                    val n = input.read(buffer)
                    if (n == -1) break
                    digest.update(buffer, 0, n)
                }
            }
            return hex(digest.digest())
        }

        fun parseSha256Text(text: String): String? =
            text.trim().split(Regex("\\s+")).firstOrNull()?.lowercase()?.takeIf {
                it.length == 64 && it.all { c -> c.isDigit() || c in 'a'..'f' }
            }

        private fun hex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }
    }
}
