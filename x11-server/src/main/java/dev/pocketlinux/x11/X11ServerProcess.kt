package dev.pocketlinux.x11

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Log
import com.termux.x11.CmdEntryPoint
import com.termux.x11.XServerService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File

private const val TAG = "X11ServerProcess"
private const val XSERVER_IFACE = "dev.pocketlinux.xserver"

private val warmupBound = java.util.concurrent.atomic.AtomicBoolean(false)

/**
 * Pre-bind the :xserver service while the app is idle so the first session
 * start doesn't pay process-spawn + libXlorie load + binder setup on the
 * critical path. The service's onCreate only loads the library — the X
 * server itself still starts on TXN_START.
 */
fun warmupXServerProcess(context: Context) {
    if (!warmupBound.compareAndSet(false, true)) return
    val appContext = context.applicationContext
    val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, b: IBinder?) {
            Log.d(TAG, ":xserver pre-bound")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            warmupBound.set(false)
        }
    }
    val ok = runCatching {
        appContext.bindService(
            Intent(appContext, XServerService::class.java), conn,
            Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        )
    }.getOrDefault(false)
    if (!ok) warmupBound.set(false)
}

/**
 * Drives the Lorie X server hosted in a dedicated :xserver process
 * (com.termux.x11.XServerService). The process split is required because
 * libXlorie stores the lorie channel in one process-global conn_fd shared
 * by server and client code; running both in-process corrupts the channel.
 */
class X11ServerProcess(private val context: Context) {

    private val _state = MutableStateFlow(ServerState.STOPPED)
    val state: StateFlow<ServerState> = _state.asStateFlow()

    @Volatile
    private var binder: IBinder? = null
    private var binderReady = CompletableDeferred<IBinder>()
    private var bound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, b: IBinder?) {
            Log.i(TAG, "xserver service connected")
            binder = b
            if (b != null && !binderReady.isCompleted) binderReady.complete(b)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "xserver service disconnected")
            binder = null
            _state.value = ServerState.STOPPED
        }

        override fun onBindingDied(name: ComponentName?) {
            binder = null
        }

        override fun onNullBinding(name: ComponentName?) {
            binder = null
        }
    }

    fun getSocketDir(): File = context.cacheDir

    fun isAvailable(): Boolean {
        val binary = File(context.applicationInfo.nativeLibraryDir, "libXlorie.so")
        return binary.exists()
    }

    private fun transact(code: Int, write: (Parcel.() -> Unit)? = null): Parcel? {
        val b = binder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        var handedOff = false
        return try {
            data.writeInterfaceToken(XSERVER_IFACE)
            write?.invoke(data)
            if (!b.transact(code, data, reply, 0)) null
            else { handedOff = true; reply }
        } catch (e: Throwable) {
            Log.w(TAG, "transact $code failed: ${e.message}")
            null
        } finally {
            data.recycle()
            // On failure/exception the reply never reaches a caller —
            // recycle it here or its native memory leaks per transaction.
            if (!handedOff) reply.recycle()
        }
    }

    /** Fire-and-forget transaction: recycles the reply immediately. */
    private fun transactVoid(code: Int, write: (Parcel.() -> Unit)? = null): Boolean {
        val reply = transact(code, write) ?: return false
        reply.recycle()
        return true
    }

    private fun transactPfd(code: Int): ParcelFileDescriptor? {
        val reply = transact(code) ?: return null
        return try {
            reply.setDataPosition(0)
            if (reply.readInt() == 0) null else reply.readFileDescriptor()
        } finally {
            reply.recycle()
        }
    }

    suspend fun start(displayNumber: Int = 0): Result<Unit> = withContext(Dispatchers.IO) {
        if (_state.value == ServerState.RUNNING) {
            Log.d(TAG, "X11 server already running")
            return@withContext Result.success(Unit)
        }

        if (!isAvailable()) {
            Log.w(TAG, "libXlorie.so not packaged")
            _state.value = ServerState.UNAVAILABLE
            return@withContext Result.success(Unit)
        }

        try {
            _state.value = ServerState.STARTING

            val socketDir = getSocketDir()
            val x11UnixDir = File(socketDir, ".X11-unix")
            x11UnixDir.mkdirs()
            val socketFile = File(x11UnixDir, "X$displayNumber")
            socketFile.delete()

            // XKB data lives in filesDir — shared across processes of the same
            // package, so extracting here is enough for the :xserver process.
            val xkbDir = File(context.filesDir, "xkb")
            extractXkbAssets(xkbDir)

            binderReady = CompletableDeferred()
            val intent = Intent(context, XServerService::class.java)
            // BIND_IMPORTANT keeps the :xserver process at foreground
            // scheduling priority — it is the frame producer, so LMK/BG
            // throttling of it shows up directly as visible jank.
            bound = context.bindService(
                intent,
                serviceConnection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            )
            check(bound) { "bindService(:xserver) refused" }
            val b = withTimeout(15_000) { binderReady.await() }
            binder = b

            val dpi = context.resources.displayMetrics.densityDpi
            // -s 0 -dpms: no screensaver / DPMS blanking inside the guest —
            // a blanked X screen just looks like a frozen desktop here.
            // -legacy-drawing: root pixmap is a memfd mapped in both processes.
            // The view copies those pixels into the window; an AHardwareBuffer
            // stays locked in the server, so the view cannot read it.
            val args = arrayOf(":$displayNumber", "-dpi", "$dpi", "-s", "0", "-dpms", "-legacy-drawing")
            Log.d(TAG, "Starting Lorie X server in :xserver: ${args.toList()}")
            check(transactVoid(XServerService.TXN_START) {
                writeStringArray(args)
            }) { "TXN_START failed" }

            // libXlorie writes the X server's log to a pipe exposed via
            // getLogcatOutput(); pump it into logcat so failures are visible.
            Thread {
                var pfd: ParcelFileDescriptor? = null
                try {
                    pfd = transactPfd(XServerService.TXN_GET_LOGCAT) ?: return@Thread
                    java.io.FileInputStream(pfd.fileDescriptor).bufferedReader().use { r ->
                        var line = r.readLine()
                        while (line != null) {
                            Log.i("LorieServer", line)
                            line = r.readLine()
                        }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "logcat pump ended: ${e.message}")
                } finally {
                    // FileInputStream.close does not own the fd — close the
                    // ParcelFileDescriptor explicitly or it leaks per start().
                    runCatching { pfd?.close() }
                }
            }.apply { isDaemon = true; name = "X11Server-logcat" }.start()

            var attempts = 0
            while (!socketFile.exists() && attempts < 250) {
                delay(20)
                attempts++
            }

            // "No socket, no session": reporting RUNNING without the socket
            // broke the startup contract and poisoned isRunning/getBindMounts.
            check(socketFile.exists()) {
                "X11 socket not created after ${attempts * 20}ms"
            }
            Log.i(TAG, "X11 socket ready: ${socketFile.absolutePath} (${attempts * 20}ms)")

            _state.value = ServerState.RUNNING
            Result.success(Unit)

        } catch (e: Exception) {
            Log.e(TAG, "Failed to start X11 server", e)
            _state.value = ServerState.ERROR
            Result.failure(e)
        }
    }

    /** One end of a fresh lorie channel socketpair; the other end is owned
     *  by the X server inside the :xserver process. Caller owns the fd. */
    suspend fun getXConnectionFd(): Int = withContext(Dispatchers.IO) {
        repeat(10) {
            val fd = try {
                transactPfd(XServerService.TXN_GET_X_CONNECTION)?.detachFd()
            } catch (e: Throwable) {
                Log.w(TAG, "getXConnection failed: ${e.message}")
                null
            }
            if (fd != null && fd >= 0) return@withContext fd
            delay(250)
        }
        -1
    }

    private fun extractXkbAssets(xkbDir: File) {
        if (File(xkbDir, "keycodes").exists() && File(xkbDir, "rules").exists()) return
        xkbDir.mkdirs()
        try {
            // tar.zst, not zip: xkb data is ~300 small text files, and solid
            // compression beats per-file deflate by ~2x here (~360KB saved).
            context.assets.open("xkb.tar.zst").use { raw ->
                org.apache.commons.compress.compressors.zstandard
                    .ZstdCompressorInputStream(raw.buffered()).use { zstd ->
                    org.apache.commons.compress.archivers.tar
                        .TarArchiveInputStream(zstd).use { tar ->
                        val root = xkbDir.canonicalPath + File.separator
                        var entry = tar.nextEntry
                        while (entry != null) {
                            val out = File(xkbDir, entry.name.removePrefix("./"))
                            if (out.canonicalPath.startsWith(root)) {
                                if (entry.isDirectory) {
                                    out.mkdirs()
                                } else {
                                    out.parentFile?.mkdirs()
                                    out.outputStream().use { tar.copyTo(it) }
                                }
                            }
                            entry = tar.nextEntry
                        }
                    }
                }
            }
            Log.i(TAG, "xkb data extracted to ${xkbDir.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract xkb assets", e)
        }
    }

    fun stop() {
        runCatching {
            transactVoid(XServerService.TXN_STOP)
        }
        binder = null
        binderReady = CompletableDeferred()
        if (bound) {
            runCatching { context.unbindService(serviceConnection) }
            bound = false
        }

        val x11UnixDir = File(getSocketDir(), ".X11-unix")
        if (x11UnixDir.exists()) {
            x11UnixDir.listFiles()?.forEach { it.delete() }
        }

        _state.value = ServerState.STOPPED
        Log.i(TAG, "X11 server stopped")
    }

    fun getServerPid(): Long? = null

    fun isRunning(): Boolean = binder != null && _state.value == ServerState.RUNNING

    fun getBindMounts(displayNumber: Int = 0): List<String> = buildList {
        if (_state.value == ServerState.RUNNING) {
            val x11UnixDir = File(getSocketDir(), ".X11-unix")
            if (x11UnixDir.exists()) {
                add("--bind=${x11UnixDir.absolutePath}:/tmp/.X11-unix")
            }
        }
    }

    enum class ServerState {
        STOPPED,
        STARTING,
        RUNNING,
        ERROR,
        UNAVAILABLE
    }
}
