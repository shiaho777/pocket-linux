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

            // libXlorie's built-in client speaks the version-matched protocol;
            // drive it through a headless LorieView and the socketpair channel
            // handed over by the :xserver process.
            // The native side uses ALooper_forThread, so it must run on a
            // Looper thread — the main thread.
            val connFd = serverProcess.getXConnectionFd()
            check(connFd >= 0) { "X connection channel unavailable" }
            withContext(Dispatchers.Main) {
                val view = com.termux.x11.LorieView(context.applicationContext)
                X11NativeRenderer.lorieView = view
                com.termux.x11.LorieView.connect(connFd)
                // Enable the stylus event channel on the server — off by
                // default; pen input only reaches the guest if we ask.
                runCatching { com.termux.x11.LorieView.requestStylusEnabled(true) }
                // Bidirectional clipboard sync — off by default; the server
                // only monitors the X11 CLIPBOARD selection once enabled.
                runCatching { view.enableClipboardSync() }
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
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { view?.disableClipboardSync() }
            runCatching { view?.detachSurface() }
            runCatching { com.termux.x11.LorieView.connect(-1) }
        }
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeDestroy()
        }
        serverProcess.stop()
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
