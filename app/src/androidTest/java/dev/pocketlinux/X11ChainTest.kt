package dev.pocketlinux

import android.graphics.PixelFormat
import android.media.ImageReader
import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pocketlinux.core.Config
import dev.pocketlinux.core.InstanceArchive
import dev.pocketlinux.core.InstanceConfig
import dev.pocketlinux.core.InstalledSystem
import dev.pocketlinux.core.Registry
import dev.pocketlinux.core.Vm
import dev.pocketlinux.x11.X11DisplayManager
import dev.pocketlinux.x11.X11NativeRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * On-device X11 chain verification (debug only): install a real X client into
 * an imported Alpine rootfs via a fast domestic mirror, bring up the embedded
 * X server, run the client, and capture actual framebuffer pixels.
 */
@RunWith(AndroidJUnit4::class)
class X11ChainTest {

    private val tag = "X11Chain"

    private fun alpineSystem(): InstalledSystem? {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        return Registry.get(ctx).systems.value.firstOrNull { it.name.startsWith("alpine") }
    }

    private suspend fun ensureAlpine(): InstalledSystem {
        alpineSystem()?.let { return it }
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val src = File(ctx.getExternalFilesDir(null), "alpine.tar.gz")
        assertTrue("push alpine.tar.gz first", src.exists())
        return InstanceArchive.importInstance(ctx, Uri.fromFile(src), "alpine-x11").getOrThrow()
    }

    @Test
    fun installXClient() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val system = ensureAlpine()
        val vm = Vm(ctx)
        val script = """
            printf 'https://mirrors.aliyun.com/alpine/v3.20/main\nhttps://mirrors.aliyun.com/alpine/v3.20/community\n' > /etc/apk/repositories
            apk update && apk add xeyes
        """.trimIndent()
        val code = withTimeoutOrNull(180_000) {
            vm.start(system, InstanceConfig(), commandOverride = listOf("/bin/sh", "-c", script))
        }
        Log.i(tag, "apk install exit=$code")
        vm.kill()
        assertTrue("apk add xeyes must succeed (got $code)", code == 0)
        assertTrue(File(Config.getSystemRootfs(ctx, system.id), "usr/bin/xeyes").exists())
    }

    @Test
    fun xeyesFirstFrame() = runBlocking { runFirstFrame(preferNative = false) }

    /** Proves the out-of-the-box default config renders a desktop frame. */
    @Test
    fun defaultConfigFirstFrame() = runBlocking { runFirstFrame(preferNative = null) }

    private fun runFirstFrame(preferNative: Boolean?) = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val system = ensureAlpine()
        assertTrue(
            "run installXClient first",
            File(Config.getSystemRootfs(ctx, system.id), "usr/bin/xeyes").exists()
        )

        val w = 640
        val h = 480
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)

        val display = X11DisplayManager(ctx)
        // null = leave the shipping default; false = force the Lorie client.
        if (preferNative != null) display.preferNativeClient = preferNative
        val started = display.startDisplayWithSocket(0)
        Log.i(tag, "display start=$started state=${display.state.value}")
        assertTrue("X display must start: ${started.exceptionOrNull()}", started.isSuccess)
        val socket = File(ctx.cacheDir, ".X11-unix/X0")
        assertTrue("X socket must exist", socket.exists())

        // Feed the renderer a real CPU-readable surface so frames land somewhere
        // we can inspect pixel-by-pixel.
        X11NativeRenderer.nativeSetSurface(reader.surface, w, h)

        val vm = Vm(ctx)
        val guest = async(Dispatchers.IO) {
            vm.start(
                system, InstanceConfig(),
                commandOverride = listOf("/bin/sh", "-c", "exec xeyes")
            )
        }

        // Poll for a non-black frame: proof the guest client connected, drew,
        // and the frame traversed the whole render path into our surface.
        var sawFrame = false
        var detail = ""
        withTimeoutOrNull(45_000) {
            while (!sawFrame) {
                kotlinx.coroutines.delay(100)
                // The real UI drives draws via Choreographer; replicate that.
                X11NativeRenderer.nativeRenderFrame()
                val img = reader.acquireLatestImage() ?: continue
                img.use {
                    val plane = it.planes[0]
                    val buf = plane.buffer
                    val stride = plane.rowStride
                    var nonBlack = 0
                    var y = 0
                    while (y < h && nonBlack < 64) {
                        var x = 0
                        while (x < w && nonBlack < 64) {
                            val off = y * stride + x * 4
                            val r = buf.get(off).toInt() and 0xFF
                            val g = buf.get(off + 1).toInt() and 0xFF
                            val b = buf.get(off + 2).toInt() and 0xFF
                            if (r > 24 || g > 24 || b > 24) nonBlack++
                            x += 4
                        }
                        y += 4
                    }
                    if (nonBlack >= 64) {
                        sawFrame = true
                        detail = "nonBlackSamples=$nonBlack"
                    }
                }
            }
        }
        Log.i(tag, "firstFrame sawFrame=$sawFrame $detail guestAlive=${!guest.isCompleted}")
        vm.kill()
        display.stopDisplay()
        reader.close()
        assertTrue("must observe a non-black desktop frame ($detail)", sawFrame)
    }
}