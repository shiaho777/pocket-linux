package dev.pocketlinux.x11

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "X11FrameBridge"

class X11FrameBridge(private val context: Context) {
    @Volatile
    var latestBitmap: Bitmap? = null
        private set

    private val frameGeneration = AtomicLong(0L)
    fun generation(): Long = frameGeneration.get()

    private var job: Job? = null
    private val prepared = AtomicBoolean(false)
    private val desktopBootstrapped = AtomicBoolean(false)
    private val lastAppliedW = AtomicInteger(0)
    private val lastAppliedH = AtomicInteger(0)
    private val mismatchCount = AtomicInteger(0)

    private val workerLock = Any()
    private var workerProc: Process? = null
    private var workerOut: BufferedOutputStream? = null
    private var workerRootfs: File? = null
    private val pixelScratch = AtomicReference<IntArray?>(null)
    private val reusableBitmap = AtomicReference<Bitmap?>(null)

    fun start(scope: CoroutineScope, intervalMs: Long = 200L) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val t0 = System.nanoTime()
                runCatching { captureOnce() }
                    .onFailure { Log.w(TAG, "capture failed: ${it.message}") }
                val spent = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                val wait = (intervalMs - spent).coerceAtLeast(20L)
                delay(wait)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        prepared.set(false)
        desktopBootstrapped.set(false)
        lastAppliedW.set(0)
        lastAppliedH.set(0)
        mismatchCount.set(0)
        killWorker()
        reusableBitmap.getAndSet(null)?.let { bmp ->
            if (!bmp.isRecycled) bmp.recycle()
        }
        pixelScratch.set(null)
        latestBitmap = null
    }

    private fun findRootfs(): File? {
        val distros = File(context.filesDir, "distros")
        if (!distros.isDirectory) return null
        distros.listFiles()?.forEach { distro ->
            val systems = File(distro, "systems")
            if (!systems.isDirectory) return@forEach
            systems.listFiles()?.forEach { system ->
                val rootfs = File(system, "rootfs")
                if (File(rootfs, "usr/bin/xwd").exists() || File(rootfs, "bin/sh").exists()) {
                    return rootfs
                }
            }
        }
        val fallback = File(context.filesDir, "distros/ubuntu/systems/e2e-ubuntu-desktop/rootfs")
        return fallback.takeIf { it.isDirectory }
    }

    private fun displaySize(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        var w: Int
        var h: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            w = bounds.width()
            h = bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            w = metrics.widthPixels
            h = metrics.heightPixels
        }
        if (w < h) {
            val t = w
            w = h
            h = t
        }
        w = (w and 1.inv()).coerceAtLeast(640)
        h = (h and 1.inv()).coerceAtLeast(480)
        return w to h
    }

    private fun baseEnv(app: Context, cache: File, loader: File): Map<String, String> = mapOf(
        "LD_LIBRARY_PATH" to listOf(
            File(app.filesDir, "lib").absolutePath,
            app.applicationInfo.nativeLibraryDir,
            File(app.filesDir, "bootstrap/lib").absolutePath,
            File(app.filesDir, "bootstrap/usr/lib").absolutePath
        ).joinToString(":"),
        "PROOT_LOADER" to loader.absolutePath,
        "PROOT_TMP_DIR" to cache.absolutePath,
        "DISPLAY" to ":0",
        "HOME" to "/root",
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "XDG_RUNTIME_DIR" to "/run/user/0"
    )

    private fun prootCmd(proot: File, rootfs: File, cache: File, shell: String): List<String> = listOf(
        proot.absolutePath,
        "--rootfs=${rootfs.absolutePath}",
        "--bind=/dev",
        "--bind=/proc",
        "--bind=/sys",
        "--bind=${cache.absolutePath}:/tmp",
        "--bind=${File(cache, "shm").absolutePath}:/dev/shm",
        "--bind=${File(cache, "run").absolutePath}:/run",
        "-0",
        "--link2symlink",
        "--pwd=/root",
        "/bin/sh",
        "-c",
        shell
    )

    private fun runInRootfs(rootfs: File, shell: String, timeoutMs: Long = 12000L): Int {
        val app = context.applicationContext
        val cache = app.cacheDir
        val proot = File(app.applicationInfo.nativeLibraryDir, "libproot.so")
        val loader = File(app.applicationInfo.nativeLibraryDir, "libloader.so")
        if (!proot.exists()) return -1
        File(cache, "shm").mkdirs()
        File(cache, "run").mkdirs()
        val pb = ProcessBuilder(prootCmd(proot, rootfs, cache, shell))
        pb.environment().putAll(baseEnv(app, cache, loader))
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (proc.isAlive && System.currentTimeMillis() < deadline) {
            Thread.sleep(40)
        }
        if (proc.isAlive) {
            proc.destroyForcibly()
            return -2
        }
        return proc.exitValue()
    }

    private fun ensurePrepared(rootfs: File, force: Boolean = false) {
        val (w, h) = displaySize()
        if (!force && prepared.get() && lastAppliedW.get() == w && lastAppliedH.get() == h) return
        val hs1 = w + 80
        val hs2 = w + 160
        val ht = w + 320
        val vs1 = h + 3
        val vs2 = h + 10
        val vt = h + 40
        val script = """
            export DISPLAY=:0
            mkdir -p /run/user/0 /var/lib/dbus /tmp/.X11-unix
            if [ ! -s /etc/machine-id ]; then
              echo 6bbf801417504c62a16d497ad308ad0f > /etc/machine-id
            fi
            cp -f /etc/machine-id /var/lib/dbus/machine-id 2>/dev/null || true
            if command -v xsetroot >/dev/null 2>&1; then
              timeout 1 xsetroot -solid '#1a5fb4' 2>/dev/null || true
            fi
            if command -v xrandr >/dev/null 2>&1; then
              timeout 3 xrandr --fb ${w}x${h} 2>/dev/null || true
              timeout 2 xrandr --newmode ${w}x${h} 200.00 ${w} ${hs1} ${hs2} ${ht} ${h} ${vs1} ${vs2} ${vt} -hsync +vsync 2>/dev/null || true
              timeout 2 xrandr --addmode screen ${w}x${h} 2>/dev/null || true
              timeout 2 xrandr --output screen --mode ${w}x${h} 2>/dev/null || true
              timeout 2 xrandr --fb ${w}x${h} 2>/dev/null || true
            fi
            true
        """.trimIndent()
        val code = runInRootfs(rootfs, script, 9000L)
        Log.i(TAG, "prepare display ${w}x${h} force=$force exit=$code")
        lastAppliedW.set(w)
        lastAppliedH.set(h)
        prepared.set(true)
    }

    private fun bootstrapDesktop(rootfs: File) {
        if (!desktopBootstrapped.compareAndSet(false, true)) return
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xfce4-desktop" version="1.0">
              <property name="backdrop" type="empty">
                <property name="screen0" type="empty">
                  <property name="monitor0" type="empty">
                    <property name="workspace0" type="empty">
                      <property name="color-style" type="int" value="1"/>
                      <property name="image-style" type="int" value="0"/>
                      <property name="rgba1" type="array">
                        <value type="double" value="0.102"/>
                        <value type="double" value="0.373"/>
                        <value type="double" value="0.706"/>
                        <value type="double" value="1.0"/>
                      </property>
                    </property>
                  </property>
                  <property name="monitorVirtual-1" type="empty">
                    <property name="workspace0" type="empty">
                      <property name="color-style" type="int" value="1"/>
                      <property name="image-style" type="int" value="0"/>
                      <property name="rgba1" type="array">
                        <value type="double" value="0.102"/>
                        <value type="double" value="0.373"/>
                        <value type="double" value="0.706"/>
                        <value type="double" value="1.0"/>
                      </property>
                    </property>
                  </property>
                  <property name="monitorbuiltin" type="empty">
                    <property name="workspace0" type="empty">
                      <property name="color-style" type="int" value="1"/>
                      <property name="image-style" type="int" value="0"/>
                      <property name="rgba1" type="array">
                        <value type="double" value="0.102"/>
                        <value type="double" value="0.373"/>
                        <value type="double" value="0.706"/>
                        <value type="double" value="1.0"/>
                      </property>
                    </property>
                  </property>
                </property>
              </property>
            </channel>
        """.trimIndent()
        runCatching {
            val cfg = File(rootfs, "root/.config/xfce4/xfconf/xfce-perchannel-xml")
            cfg.mkdirs()
            File(cfg, "xfce4-desktop.xml").writeText(xml)
            val auto = File(rootfs, "root/.config/autostart")
            auto.mkdirs()
            File(auto, "pl-term.desktop").writeText(
                """
                [Desktop Entry]
                Type=Application
                Name=PocketLinux Terminal
                Exec=xfce4-terminal --geometry=96x30+60+60 -T PocketLinux
                OnlyShowIn=XFCE;
                X-XFCE-Autostart-Override=true
                """.trimIndent()
            )
            File(auto, "pl-clock.desktop").writeText(
                """
                [Desktop Entry]
                Type=Application
                Name=PocketLinux Clock
                Exec=xclock -digital -update 1 -geometry 420x100+700+80 -bg yellow -fg black
                OnlyShowIn=XFCE;
                X-XFCE-Autostart-Override=true
                """.trimIndent()
            )
        }.onFailure { Log.w(TAG, "write desktop config failed: ${it.message}") }

        val script = """
            export DISPLAY=:0
            export HOME=/root
            for pid in ${'$'}(pgrep -x xfdesktop 2>/dev/null); do kill -9 ${'$'}pid 2>/dev/null; done
            if command -v xsetroot >/dev/null 2>&1; then
              timeout 1 xsetroot -solid '#1a5fb4' 2>/dev/null || true
            fi
            (
              i=0
              while [ ${'$'}i -lt 8 ]; do
                for pid in ${'$'}(pgrep -x xfdesktop 2>/dev/null); do kill -9 ${'$'}pid 2>/dev/null; done
                timeout 1 xsetroot -solid '#1a5fb4' 2>/dev/null || true
                sleep 1
                i=${'$'}((i+1))
              done
            ) >/tmp/pl-blue-loop.log 2>&1 &
            if ! pgrep -x xclock >/dev/null 2>&1 && command -v xclock >/dev/null 2>&1; then
              xclock -digital -update 1 -geometry 500x140+700+80 -bg yellow -fg black >/tmp/pl-clock.log 2>&1 &
            fi
            if ! pgrep -x xfce4-terminal >/dev/null 2>&1 && ! pgrep -x xterm >/dev/null 2>&1; then
              if command -v xfce4-terminal >/dev/null 2>&1; then
                xfce4-terminal --geometry=90x28+40+60 -T PocketLinux >/tmp/pl-term.log 2>&1 &
              elif command -v xterm >/dev/null 2>&1; then
                xterm -geometry 90x28+40+60 -bg white -fg black -title PocketLinux >/tmp/pl-term.log 2>&1 &
              fi
            fi
            if ! pgrep -x xeyes >/dev/null 2>&1 && command -v xeyes >/dev/null 2>&1; then
              xeyes -geometry 260x200+500+320 -bg white -fg black >/tmp/pl-eyes.log 2>&1 &
            fi
            true
        """.trimIndent()
        val code = runInRootfs(rootfs, script, 6000L)
        Log.i(TAG, "bootstrap desktop exit=$code")
    }

    private fun killWorker() {
        synchronized(workerLock) {
            killWorkerUnlocked()
        }
    }

    private fun ensureWorker(rootfs: File): Boolean {
        synchronized(workerLock) {
            val alive = workerProc?.isAlive == true && workerOut != null && workerRootfs?.absolutePath == rootfs.absolutePath
            if (alive) return true
            killWorkerUnlocked()
            val app = context.applicationContext
            val cache = app.cacheDir
            val proot = File(app.applicationInfo.nativeLibraryDir, "libproot.so")
            val loader = File(app.applicationInfo.nativeLibraryDir, "libloader.so")
            if (!proot.exists()) return false
            File(cache, "shm").mkdirs()
            File(cache, "run").mkdirs()
            val shell = """
                export DISPLAY=:0 HOME=/root
                mkdir -p /tmp /run/user/0
                while IFS= read -r line; do
                  case "${'$'}line" in
                    CAP)
                      rm -f /tmp/xfce-frame.ready /tmp/xfce-frame.xwd
                      if command -v xwd >/dev/null 2>&1; then
                        timeout 4 xwd -root -silent -out /tmp/xfce-frame.xwd 2>/tmp/xfce-frame.err
                        ec=${'$'}?
                      else
                        ec=127
                      fi
                      if [ -s /tmp/xfce-frame.xwd ]; then
                        echo ok > /tmp/xfce-frame.ready
                      else
                        echo fail:${'$'}ec > /tmp/xfce-frame.ready
                      fi
                      ;;
                    exit|quit)
                      exit 0
                      ;;
                  esac
                done
            """.trimIndent()
            return try {
                val pb = ProcessBuilder(prootCmd(proot, rootfs, cache, shell))
                pb.environment().putAll(baseEnv(app, cache, loader))
                pb.redirectErrorStream(true)
                val proc = pb.start()
                val out = BufferedOutputStream(proc.outputStream)
                workerProc = proc
                workerOut = out
                workerRootfs = rootfs
                Log.i(TAG, "capture worker started pid=${proc.hashCode()}")
                true
            } catch (t: Throwable) {
                Log.e(TAG, "start worker failed: ${t.message}", t)
                false
            }
        }
    }

    private fun killWorkerUnlocked() {
        runCatching { workerOut?.write("exit\n".toByteArray()); workerOut?.flush() }
        runCatching { workerOut?.close() }
        workerOut = null
        workerProc?.let { p ->
            if (p.isAlive) {
                p.destroyForcibly()
                runCatching { p.waitFor(400, TimeUnit.MILLISECONDS) }
            }
        }
        workerProc = null
        workerRootfs = null
    }

    private fun requestCapture(rootfs: File, timeoutMs: Long = 5000L): File? {
        val app = context.applicationContext
        val cache = app.cacheDir
        val out = File(cache, "xfce-frame.xwd")
        val ready = File(cache, "xfce-frame.ready")
        if (!ensureWorker(rootfs)) return null
        ready.delete()
        synchronized(workerLock) {
            val outStream = workerOut ?: return null
            val proc = workerProc ?: return null
            if (!proc.isAlive) {
                killWorkerUnlocked()
                return null
            }
            try {
                outStream.write("CAP\n".toByteArray())
                outStream.flush()
            } catch (t: Throwable) {
                Log.w(TAG, "worker write failed: ${t.message}")
                killWorkerUnlocked()
                return null
            }
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (ready.exists()) {
                val status = runCatching { ready.readText().trim() }.getOrDefault("")
                if (status.startsWith("ok") && out.exists() && out.length() > 1000L) {
                    return out
                }
                Log.w(TAG, "worker capture status=$status size=${if (out.exists()) out.length() else -1}")
                return null
            }
            if (workerProc?.isAlive != true) {
                Log.w(TAG, "worker died mid capture")
                killWorker()
                return null
            }
            Thread.sleep(15)
        }
        Log.w(TAG, "worker capture timeout")
        killWorker()
        return null
    }

    private fun captureFallbackOnce(rootfs: File): File? {
        val app = context.applicationContext
        val cache = app.cacheDir
        val proot = File(app.applicationInfo.nativeLibraryDir, "libproot.so")
        val loader = File(app.applicationInfo.nativeLibraryDir, "libloader.so")
        if (!proot.exists()) return null
        File(cache, "shm").mkdirs()
        File(cache, "run").mkdirs()
        val out = File(cache, "xfce-frame.xwd")
        val shell = "export DISPLAY=:0; timeout 4 xwd -root -silent -out /tmp/xfce-frame.xwd"
        val pb = ProcessBuilder(prootCmd(proot, rootfs, cache, shell))
        pb.environment().putAll(baseEnv(app, cache, loader))
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val deadline = System.currentTimeMillis() + 6000L
        while (proc.isAlive && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        if (proc.isAlive) proc.destroyForcibly()
        return out.takeIf { it.exists() && it.length() > 1000L }
    }

    private fun captureOnce() {
        val rootfs = findRootfs() ?: return
        ensurePrepared(rootfs)
        var out = requestCapture(rootfs)
        if (out == null) {
            out = captureFallbackOnce(rootfs)
        }
        if (out == null) {
            Log.w(TAG, "xwd missing")
            return
        }
        val bmp = XwdParser.decodeFile(out, pixelScratch, reusableBitmap) ?: run {
            Log.w(TAG, "xwd decode failed size=${out.length()}")
            return
        }
        latestBitmap = bmp
        frameGeneration.incrementAndGet()
        Log.i(TAG, "frame ${bmp.width}x${bmp.height}")
        val (tw, th) = displaySize()
        if (bmp.width != tw || bmp.height != th) {
            val n = mismatchCount.incrementAndGet()
            if (n <= 8 || n % 10 == 0) {
                Log.w(TAG, "frame size mismatch got ${bmp.width}x${bmp.height} want ${tw}x${th} n=$n")
            }
            if (n <= 12 || n % 8 == 0) {
                prepared.set(false)
                ensurePrepared(rootfs, force = true)
            }
        } else {
            mismatchCount.set(0)
        }
        if (bmp.width > 200 && bmp.height > 200 && !desktopBootstrapped.get()) {
            Thread({
                runCatching { bootstrapDesktop(rootfs) }
                    .onFailure { Log.w(TAG, "bootstrap async failed: ${it.message}") }
            }, "X11-desktop-bootstrap").apply {
                isDaemon = true
                start()
            }
        }
    }
}

object XwdParser {
    fun decode(data: ByteArray): Bitmap? {
        return decodeBytes(data, null, null)
    }

    fun decodeFile(
        file: File,
        scratchRef: AtomicReference<IntArray?>?,
        bitmapRef: AtomicReference<Bitmap?>?
    ): Bitmap? {
        val len = file.length().toInt()
        if (len < 120) return null
        val data = ByteArray(len)
        DataInputStream(FileInputStream(file)).use { it.readFully(data) }
        return decodeBytes(data, scratchRef, bitmapRef)
    }

    private fun decodeBytes(
        data: ByteArray,
        scratchRef: AtomicReference<IntArray?>?,
        bitmapRef: AtomicReference<Bitmap?>?
    ): Bitmap? {
        if (data.size < 120) return null
        fun be32(o: Int): Int =
            ((data[o].toInt() and 0xff) shl 24) or
                ((data[o + 1].toInt() and 0xff) shl 16) or
                ((data[o + 2].toInt() and 0xff) shl 8) or
                (data[o + 3].toInt() and 0xff)

        val headerSize = be32(0)
        val width = be32(16)
        val height = be32(20)
        val byteOrder = be32(28)
        val bitsPerPixel = be32(44)
        val bytesPerLine = be32(48)
        val ncolors = be32(76)
        if (width <= 0 || height <= 0 || width > 8192 || height > 8192) return null
        if (bitsPerPixel != 24 && bitsPerPixel != 32) return null
        val off = headerSize + ncolors * 12
        if (off + bytesPerLine.toLong() * height > data.size) return null
        val count = width * height
        var pixels = scratchRef?.get()
        if (pixels == null || pixels.size != count) {
            pixels = IntArray(count)
            scratchRef?.set(pixels)
        }
        val bpp = bitsPerPixel / 8
        val msb = byteOrder == 1
        if (bitsPerPixel == 32) {
            var i = 0
            for (y in 0 until height) {
                var p = off + y * bytesPerLine
                val end = p + width * 4
                while (p < end) {
                    val r: Int
                    val g: Int
                    val b: Int
                    if (msb) {
                        r = data[p].toInt() and 0xff
                        g = data[p + 1].toInt() and 0xff
                        b = data[p + 2].toInt() and 0xff
                    } else {
                        b = data[p].toInt() and 0xff
                        g = data[p + 1].toInt() and 0xff
                        r = data[p + 2].toInt() and 0xff
                    }
                    pixels[i++] = -0x1000000 or (r shl 16) or (g shl 8) or b
                    p += 4
                }
            }
        } else {
            var i = 0
            for (y in 0 until height) {
                var p = off + y * bytesPerLine
                for (x in 0 until width) {
                    val r: Int
                    val g: Int
                    val b: Int
                    if (msb) {
                        r = data[p].toInt() and 0xff
                        g = data[p + 1].toInt() and 0xff
                        b = data[p + 2].toInt() and 0xff
                    } else {
                        b = data[p].toInt() and 0xff
                        g = data[p + 1].toInt() and 0xff
                        r = data[p + 2].toInt() and 0xff
                    }
                    pixels[i++] = -0x1000000 or (r shl 16) or (g shl 8) or b
                    p += 3
                }
            }
        }
        val existing = bitmapRef?.get()
        if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height) {
            existing.setPixels(pixels, 0, width, 0, 0, width, height)
            existing.density = Bitmap.DENSITY_NONE
            return existing
        }
        val created = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        created.setPixels(pixels, 0, width, 0, 0, width, height)
        created.density = Bitmap.DENSITY_NONE
        val old = bitmapRef?.getAndSet(created)
        if (old != null && old !== created && !old.isRecycled) {
            old.recycle()
        }
        return created
    }
}
