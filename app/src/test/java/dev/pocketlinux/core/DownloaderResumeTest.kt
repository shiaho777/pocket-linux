package dev.pocketlinux.core

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression for the flaky-network download fix. A custom interceptor serves
 * a truncated stream on the first call (simulating a dropped link) and the
 * remainder on the Range resume — deterministic, no real sockets involved.
 */
class DownloaderResumeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256")
        .digest(payload).joinToString("") { "%02x".format(it) }

    /** A source that throws IOException after delivering [limit] bytes. */
    private class TruncatingSource(delegate: Source, private val limit: Long) :
        ForwardingSource(delegate) {
        private var delivered = 0L
        override fun read(sink: Buffer, byteCount: Long): Long {
            if (delivered >= limit) throw IOException("simulated connection drop")
            val allowed = minOf(byteCount, limit - delivered)
            val n = super.read(sink, allowed)
            if (n > 0) delivered += n
            return n
        }
    }

    private fun client(handler: (okhttp3.Request, Int) -> Response): OkHttpClient {
        val calls = AtomicInteger(0)
        return OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                handler(chain.request(), calls.incrementAndGet())
            })
            .build()
    }

    private fun response(req: okhttp3.Request, code: Int, body: okio.BufferedSource, len: Long, range: String? = null): Response {
        val b = okhttp3.Response.Builder()
            .request(req).protocol(Protocol.HTTP_1_1).code(code)
            .message(if (code == 206) "Partial Content" else "OK")
            .header("Content-Length", len.toString())
        if (range != null) b.header("Content-Range", range)
        val rb = object : okhttp3.ResponseBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = len
            override fun source() = body
        }
        return b.body(rb).build()
    }

    @Test
    fun `resumes after mid-transfer drop`() = runBlocking {
        val dest = File(tmp.root, "asset.bin")
        val cut = 64 * 1024L
        val c = client { req, call ->
            if (call == 1) {
                // Full-length headers, but the stream dies after 64KB.
                val src = TruncatingSource(Buffer().write(payload), cut).buffer()
                response(req, 200, src, payload.size.toLong())
            } else {
                // Resume: serve from the requested offset to the end.
                val offset = req.header("Range")!!.removePrefix("bytes=").removeSuffix("-").toLong()
                val rest = Buffer().write(payload, offset.toInt(), (payload.size - offset).toInt())
                response(req, 206, rest, (payload.size - offset),
                    "bytes $offset-${payload.size - 1}/${payload.size}")
            }
        }

        val result = Downloader(c).download("https://example.test/asset", dest, expectedSha256 = sha)

        assertTrue("resume should succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `verified complete file is reused without network`() = runBlocking {
        val dest = File(tmp.root, "asset.bin")
        dest.writeBytes(payload)
        val c = client { _, _ -> throw AssertionError("must not hit network") }

        val result = Downloader(c).download("https://example.test/asset", dest, expectedSha256 = sha)

        assertTrue(result.isSuccess)
    }

    @Test
    fun `checksum mismatch fails fast without retry`() = runBlocking {
        val dest = File(tmp.root, "asset.bin")
        val calls = AtomicInteger(0)
        val c = client { req, _ ->
            calls.incrementAndGet()
            response(req, 200, Buffer().write(payload), payload.size.toLong())
        }

        val result = Downloader(c).download(
            "https://example.test/asset", dest, expectedSha256 = "0".repeat(64)
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("SHA-256") == true)
        assertEquals(1, calls.get())
        assertTrue(!dest.exists())
    }

    @Test
    fun `incomplete transfer retries instead of failing as corrupt`() = runBlocking {
        val dest = File(tmp.root, "asset.bin")
        val cut = 100 * 1024L
        val calls = AtomicInteger(0)
        val c = client { req, call ->
            calls.incrementAndGet()
            if (call == 1) {
                // Stream ends cleanly (EOF) but short of Content-Length.
                val short = Buffer().write(payload, 0, cut.toInt())
                response(req, 200, short, payload.size.toLong())
            } else {
                val offset = req.header("Range")!!.removePrefix("bytes=").removeSuffix("-").toLong()
                val rest = Buffer().write(payload, offset.toInt(), (payload.size - offset).toInt())
                response(req, 206, rest, (payload.size - offset),
                    "bytes $offset-${payload.size - 1}/${payload.size}")
            }
        }

        val result = Downloader(c).download("https://example.test/asset", dest, expectedSha256 = sha)

        assertTrue("short EOF must resume, not fail: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(payload, dest.readBytes())
        assertTrue(calls.get() >= 2)
    }

    @Test
    fun `falls through to mirror when primary fails`() = runBlocking {
        val dest = File(tmp.root, "asset.bin")
        val seenHosts = mutableListOf<String>()
        val c = client { req, _ ->
            seenHosts.add(req.url.host)
            if (req.url.host == "primary.test") {
                throw IOException("primary blocked")
            }
            response(req, 200, Buffer().write(payload), payload.size.toLong())
        }

        val result = Downloader(c).download(
            listOf("https://primary.test/asset", "https://mirror.test/asset"),
            dest, expectedSha256 = sha
        )

        assertTrue("mirror should succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(payload, dest.readBytes())
        assertTrue(seenHosts.contains("primary.test"))
        assertTrue(seenHosts.contains("mirror.test"))
    }

    @Test
    fun `misaligned 206 restarts from zero instead of appending`() = runBlocking {
        val dest = File(tmp.root, "asset.bin")
        // A stale partial from an earlier interrupted pass.
        dest.writeBytes(payload.copyOfRange(0, 64 * 1024))
        val c = client { req, _ ->
            // Server ignores our offset and serves a 206 starting at 0 —
            // appending it would corrupt the file; it must be treated as a
            // full response and truncated.
            response(req, 206, Buffer().write(payload), payload.size.toLong(),
                "bytes 0-${payload.size - 1}/${payload.size}")
        }

        val result = Downloader(c).download("https://example.test/asset", dest, expectedSha256 = sha)

        assertTrue("misaligned 206 must recover: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(payload, dest.readBytes())
    }
}