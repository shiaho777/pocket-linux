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
    ): Result<File> = download(listOf(url), destFile, expectedSha256, onProgress)

    /** Multi-source download: try each candidate URL in order, resuming from
     *  the same partial file. A blocked/slow primary falls through to mirrors
     *  without losing already-downloaded bytes. */
    suspend fun download(
        urls: List<String>,
        destFile: File,
        expectedSha256: String? = null,
        onProgress: (downloaded: Long, total: Long, speedBps: Long) -> Unit = { _, _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        destFile.parentFile?.mkdirs()
        val candidates = urls.ifEmpty { return@withContext Result.failure(Exception("no download URL")) }

        // A completed, verified file from a previous run is reused as-is.
        val existingSize = if (destFile.exists()) destFile.length() else 0L
        if (existingSize > 0 && expectedSha256 != null &&
            sha256(destFile).equals(expectedSha256, ignoreCase = true)
        ) {
            onProgress(existingSize, existingSize, 0L)
            return@withContext Result.success(destFile)
        }

        // Flaky networks (mobile data, congested CDN, IPv6 fallback stalls)
        // drop a single connection mid-transfer. Instead of failing the whole
        // install, retry and RESUME from the bytes already on disk. Each pass
        // appends via a Range request, so progress is never lost. After a few
        // failed passes on one source, move to the next mirror.
        var lastError: Exception? = null
        var attempt = 0
        while (attempt < MAX_DOWNLOAD_ATTEMPTS) {
            attempt++
            val url = candidates[(attempt - 1) / PASSES_PER_SOURCE % candidates.size]
            try {
                val result = downloadPass(url, destFile, expectedSha256, onProgress)
                if (result.isSuccess) return@withContext result
                val e = result.exceptionOrNull()
                // A checksum mismatch means the bytes are wrong, not the
                // network — retrying won't help; surface it immediately.
                if (e is Sha256MismatchException) return@withContext result
                lastError = e as? Exception ?: Exception(e)
                android.util.Log.w("Downloader", "pass $attempt ($url) failed: ${lastError?.message}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                android.util.Log.w("Downloader", "pass $attempt threw: ${e.javaClass.simpleName}: ${e.message}")
            }
            if (attempt < MAX_DOWNLOAD_ATTEMPTS) {
                currentCoroutineContext().ensureActive()
                kotlinx.coroutines.delay(RETRY_BACKOFF_MS * attempt)
            }
        }
        Result.failure(lastError ?: Exception("download failed after $MAX_DOWNLOAD_ATTEMPTS attempts"))
    }

    /** One connection pass: resume from the current file size, append bytes,
     *  verify the digest on completion. Returns failure on any network error
     *  so the caller can retry from the new (larger) offset. */
    private suspend fun downloadPass(
        url: String,
        destFile: File,
        expectedSha256: String?,
        onProgress: (Long, Long, Long) -> Unit
    ): Result<File> {
        val existingSize = if (destFile.exists()) destFile.length() else 0L
        val requestBuilder = Request.Builder().url(url)
        if (existingSize > 0) requestBuilder.addHeader("Range", "bytes=$existingSize-")

        client.newCall(requestBuilder.build()).execute().use { response ->
            if (response.code == 416 && existingSize > 0) {
                // Offset at/past EOF but sha didn't match earlier: stale
                // leftover — drop it and start clean on the next pass.
                destFile.delete()
                return Result.failure(Exception("stale partial dropped"))
            }
            if (!response.isSuccessful && response.code != 206) {
                return Result.failure(Exception("HTTP ${response.code}: ${response.message}"))
            }
            val body = response.body
                ?: return Result.failure(Exception("Empty response body"))

            var resumed = response.code == 206 && existingSize > 0
            if (resumed) {
                // A 206 whose range starts elsewhere than our offset would
                // append misaligned bytes — treat it as a full response and
                // truncate instead of corrupting the partial file.
                val rangeStart = response.header("Content-Range")
                    ?.substringAfter("bytes ", "")
                    ?.substringBefore("-")
                    ?.trim()?.toLongOrNull()
                if (rangeStart != null && rangeStart != existingSize) {
                    android.util.Log.w(
                        "Downloader",
                        "206 range start $rangeStart != offset $existingSize — restarting from zero"
                    )
                    resumed = false
                }
            }
            val totalSize = if (resumed) {
                response.header("Content-Range")?.substringAfter("/")?.toLongOrNull()
                    ?: (existingSize + body.contentLength())
            } else {
                body.contentLength()
            }

            var downloaded = if (resumed) existingSize else 0L
            RandomAccessFile(destFile, "rw").use { raf ->
                if (resumed) raf.seek(existingSize) else raf.setLength(0)
                val buffer = ByteArray(Config.DOWNLOAD_BUFFER_SIZE)
                var lastTickAt = System.currentTimeMillis()
                var lastTickBytes = downloaded
                onProgress(downloaded, totalSize, 0L)

                body.byteStream().use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n == -1) break
                        raf.write(buffer, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastTickAt >= 200) {
                            val seconds = (now - lastTickAt) / 1000.0
                            onProgress(
                                downloaded, totalSize,
                                if (seconds > 0) ((downloaded - lastTickBytes) / seconds).toLong() else 0L
                            )
                            lastTickAt = now
                            lastTickBytes = downloaded
                        }
                    }
                    onProgress(downloaded, totalSize, 0L)
                }
            }

            // The connection ended (EOF) before all bytes arrived — a dropped
            // link, NOT corruption. Keep the partial file and let the caller
            // resume from the new offset instead of failing the install.
            if (totalSize > 0 && downloaded < totalSize) {
                return Result.failure(
                    java.io.IOException("incomplete transfer: $downloaded/$totalSize bytes")
                )
            }

            if (expectedSha256 != null) {
                val actual = sha256(destFile)
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    // Wrong bytes (corruption / wrong asset) — delete and do
                    // not retry; a fresh download is the caller's decision.
                    destFile.delete()
                    return Result.failure(Sha256MismatchException())
                }
            }
            return Result.success(destFile)
        }
    }

    private class Sha256MismatchException : Exception("SHA-256 mismatch")

    fun fetchText(url: String): String? = fetchText(listOf(url))

    /** Try each candidate URL (primary + mirrors) until one returns text. */
    fun fetchText(urls: List<String>): String? {
        // Checksum fetch is on the critical install path; a transient failure
        // here aborts the whole install. Retry a few times per source and log
        // the real cause instead of swallowing it into a generic hint.
        for (url in urls.ifEmpty { return null }) {
            var lastError: Exception? = null
            repeat(3) { attempt ->
                try {
                    client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                        if (response.isSuccessful) return response.body?.string()
                        android.util.Log.w("Downloader", "fetchText HTTP ${response.code} for $url")
                    }
                } catch (e: Exception) {
                    lastError = e
                    android.util.Log.w("Downloader", "fetchText attempt ${attempt + 1} failed: ${e.javaClass.simpleName}: ${e.message}")
                }
                if (attempt < 2) Thread.sleep(500L * (attempt + 1))
            }
            android.util.Log.e("Downloader", "fetchText giving up on $url", lastError)
        }
        return null
    }

    companion object {
        /** Connection passes before giving up. Each resumes from disk, so a
         *  flaky link that drops every ~30s still makes forward progress. */
        private const val MAX_DOWNLOAD_ATTEMPTS = 24
        /** Failed passes on one source before rotating to the next mirror. */
        private const val PASSES_PER_SOURCE = 4
        private const val RETRY_BACKOFF_MS = 1000L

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
