package dev.pocketlinux.x11

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "X11DisplayManager"

class X11DisplayManager(private val context: Context) {

    private val _state = MutableStateFlow(DisplayState.DISCONNECTED)
    val state: StateFlow<DisplayState> = _state.asStateFlow()

    private val _displayNumber = MutableStateFlow<Int?>(null)
    val displayNumber: StateFlow<Int?> = _displayNumber.asStateFlow()

    val serverProcess = X11ServerProcess(context)

    /** When true, try the self-built C client first. It is currently OFF by
     *  default: its wire protocol (fixed 64-byte events + memfd frames) does
     *  not match the bundled libXlorie server (shared-memory + damaged-rows),
     *  which produced short reads and a black desktop. The version-matched
     *  LorieView client is the verified working path (first-frame proven on
     *  an arm64 emulator). Keep the C client as an opt-in experiment. */
    var preferNativeClient: Boolean = false

    fun getX11SocketDir(): File {
        return context.cacheDir
    }

    suspend fun startDisplayWithSocket(
        displayNumber: Int = 0,
        @Suppress("UNUSED_PARAMETER") rootfsPath: File? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            _state.value = DisplayState.CONNECTING

            val socketDir = getX11SocketDir()
            val x11UnixDir = File(socketDir, ".X11-unix")
            x11UnixDir.mkdirs()

            val socketFile = File(x11UnixDir, "X$displayNumber")
            if (socketFile.exists()) {
                socketFile.delete()
            }

            Log.d(TAG, "Starting X11 display, socket dir: ${socketDir.absolutePath}")

            check(serverProcess.isAvailable()) { "X server binary unavailable" }
            serverProcess.start(displayNumber).getOrThrow()

            var socketReady = socketFile.exists()
            if (!socketReady) {
                for (i in 1..20) {
                    kotlinx.coroutines.delay(500)
                    if (socketFile.exists()) {
                        socketReady = true
                        Log.d(TAG, "X11 socket ready after ${i * 500}ms")
                        break
                    }
                }
            }
            check(socketReady) { "X11 socket not created after 10s" }
            check(X11NativeRenderer.isLoaded) { "Native X11 library unavailable" }

            withContext(Dispatchers.Main) {
                // A previous session's headless view may still be alive if
                // stopDisplay was skipped on an error path — release it first.
                runCatching { X11NativeRenderer.lorieView?.release() }
                X11NativeRenderer.lorieView = null
                X11NativeRenderer.setClipboardContext(context)

                // Primary path: the self-built C client (connection.c +
                // renderer.c) owns the channel and renders via EGL. Only
                // fetch a channel when this path is actually tried — an
                // unused detached fd leaks a socketpair end per start.
                val nativeOk = if (preferNativeClient) {
                    val connFd = withContext(Dispatchers.IO) { serverProcess.getXConnectionFd() }
                    if (connFd < 0) false
                    else runCatching { X11NativeRenderer.nativeInit(connFd) }.getOrDefault(false)
                } else false
                if (nativeOk) {
                    X11NativeRenderer.nativeActive = true
                    runCatching { X11NativeRenderer.enableNativeClipboardSync() }
                    X11NativeRenderer.reapplyCurrentSurface()
                    Log.i(TAG, "Display client: self-built C renderer")
                } else {
                    // libXlorie's version-matched built-in client (the default).
                    // If the C client was attempted and failed it closed its
                    // channel, so ask the server for a fresh one.
                    if (preferNativeClient) {
                        Log.w(TAG, "C renderer init failed — falling back to LorieView client")
                    } else {
                        Log.i(TAG, "Display client: libXlorie LorieView (default)")
                    }
                    X11NativeRenderer.nativeActive = false
                    val fallbackFd = withContext(Dispatchers.IO) {
                        serverProcess.getXConnectionFd()
                    }
                    check(fallbackFd >= 0) { "X connection channel unavailable for fallback" }
                    val view = com.termux.x11.LorieView(context.applicationContext)
                    X11NativeRenderer.lorieView = view
                    com.termux.x11.LorieView.connect(fallbackFd)
                    // Enable the stylus event channel on the server — off by
                    // default; pen input only reaches the guest if we ask.
                    runCatching { com.termux.x11.LorieView.requestStylusEnabled(true) }
                    // Bidirectional clipboard sync — off by default; the server
                    // only monitors the X11 CLIPBOARD selection once enabled.
                    runCatching { view.enableClipboardSync() }
                    X11NativeRenderer.reapplyCurrentSurface()
                }
            }

            _displayNumber.value = displayNumber
            _state.value = DisplayState.CONNECTED

            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start X11 display", e)
            _state.value = DisplayState.ERROR
            Result.failure(e)
        }
    }



    fun stopDisplay() {
        val view = X11NativeRenderer.lorieView
        X11NativeRenderer.lorieView = null
        val wasNative = X11NativeRenderer.nativeActive
        // Disable clipboard sync BEFORE clearing nativeActive — the disable
        // call gates on that flag and would silently skip notifying the server.
        if (wasNative) {
            runCatching { X11NativeRenderer.disableNativeClipboardSync() }
        }
        X11NativeRenderer.nativeActive = false
        // Reset per-session frame policy so the next session starts clean.
        X11NativeRenderer.setNativeFrameRate(0)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            // release() disconnects THIS view's own native client (not the
            // global static ptr — a fast restart may already own a new one),
            // cancels keepAlive and frees the native client.
            runCatching { view?.detachSurface() }
            runCatching { view?.release() }
        }
        if (X11NativeRenderer.isLoaded) {
            // Tears down the C client/connection when present; a no-op for
            // the Lorie fallback path (its handles were never created).
            X11NativeRenderer.nativeDestroy()
        }
        serverProcess.stop()
        // A killed server can't unlink its own socket — remove it here so a
        // stopped session leaves no stale X0 behind (next-start cleanup alone
        // violated the "no residue after stop" contract on force-kill paths).
        _displayNumber.value?.let { n ->
            runCatching { File(getX11SocketDir(), ".X11-unix/X$n").delete() }
        }
        _state.value = DisplayState.DISCONNECTED
        _displayNumber.value = null
    }

    fun isX11Available(): Boolean = X11NativeRenderer.isLoaded || serverProcess.isAvailable()

    fun getDisplayEnv(): String? {
        return displayNumber.value?.let { ":$it" }
    }

    fun getX11Environment(): Map<String, String> = buildMap {
        displayNumber.value?.let { display ->
            put("DISPLAY", ":$display")
            put("PULSE_SERVER", "tcp:127.0.0.1:4713")
        }
    }

    fun getBindMounts(): List<String> = serverProcess.getBindMounts(
        displayNumber.value ?: 0
    )

    @Volatile
    var currentThermalFrameSkip: Int = 0
        private set

    fun setThermalFrameSkip(skipCount: Int) {
        currentThermalFrameSkip = skipCount

        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSetFrameSkip(skipCount)
        }
    }

    enum class DisplayState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        ERROR
    }
}
