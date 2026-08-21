package dev.pocketlinux.x11

import android.content.Context
import android.system.Os
import android.util.Log
import com.termux.x11.CmdEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "X11ServerProcess"

class X11ServerProcess(private val context: Context) {

    private val _state = MutableStateFlow(ServerState.STOPPED)
    val state: StateFlow<ServerState> = _state.asStateFlow()

    private var serverThread: Thread? = null

    fun getSocketDir(): File = context.cacheDir

    fun isAvailable(): Boolean {
        val binary = java.io.File(context.applicationInfo.nativeLibraryDir, "libXlorie.so")
        return binary.exists()
    }

    suspend fun start(displayNumber: Int = 0): Result<Unit> = withContext(Dispatchers.IO) {
        if (_state.value == ServerState.RUNNING) {
            Log.d(TAG, "X11 server already running")
            return@withContext Result.success(Unit)
        }

        if (!CmdEntryPoint.isLoaded) {
            try {
                System.loadLibrary("Xlorie")
                CmdEntryPoint.isLoaded = true
                Log.i(TAG, "libXlorie.so loaded successfully")
            } catch (e: UnsatisfiedLinkError) {
                Log.w(TAG, "libXlorie.so not available: ${e.message}")
                _state.value = ServerState.UNAVAILABLE
                return@withContext Result.success(Unit)
            }
        }

        try {
            _state.value = ServerState.STARTING

            val socketDir = getSocketDir()
            val x11UnixDir = File(socketDir, ".X11-unix")
            x11UnixDir.mkdirs()
            val socketFile = File(x11UnixDir, "X$displayNumber")
            socketFile.delete()

            CmdEntryPoint.ctx = context.applicationContext

            runCatching {
                Os.setenv("X11_UNIX_SOCKET", socketDir.absolutePath, true)
                Os.setenv("TMPDIR",          context.cacheDir.absolutePath, true)
                Os.setenv("HOME",            context.filesDir.absolutePath, true)
            }

            val xkbDir = File(context.filesDir, "xkb")
            runCatching { Os.setenv("XKB_CONFIG_ROOT", xkbDir.absolutePath, true) }

            val dpi = context.resources.displayMetrics.densityDpi
            val args = arrayOf(":$displayNumber", "-dpi", "$dpi")
            Log.d(TAG, "Starting Lorie X server: ${args.toList()}")

            val thread = Thread({
                try {
                    val ok = CmdEntryPoint.start(args)
                    Log.i(TAG, "Lorie X server exited (ok=$ok)")
                } catch (e: Throwable) {
                    Log.e(TAG, "Lorie X server crashed: ${e.message}")
                } finally {
                    if (_state.value != ServerState.STOPPED) {
                        _state.value = ServerState.STOPPED
                    }

                    socketFile.delete()
                }
            }, "X11Server-lorie")
            thread.isDaemon = true
            thread.start()
            serverThread = thread

            var attempts = 0
            while (!socketFile.exists() && attempts < 50) {
                delay(100)
                attempts++
            }

            if (!thread.isAlive) {

                Log.e(TAG, "X11 server thread died before socket appeared")
                _state.value = ServerState.ERROR
                return@withContext Result.failure(Exception("X server exited immediately"))
            }

            if (socketFile.exists()) {
                Log.i(TAG, "X11 socket ready: ${socketFile.absolutePath}")
            } else {
                Log.w(TAG, "Socket not yet created after ${attempts * 100}ms — continuing anyway")
            }

            _state.value = ServerState.RUNNING
            Result.success(Unit)

        } catch (e: Exception) {
            Log.e(TAG, "Failed to start X11 server", e)
            _state.value = ServerState.ERROR
            Result.failure(e)
        }
    }

    fun stop() {
        serverThread?.let { t ->
            t.interrupt()

            runCatching { t.join(1000) }
            Log.i(TAG, "X11 server thread stopped")
        }
        serverThread = null

        val x11UnixDir = File(getSocketDir(), ".X11-unix")
        if (x11UnixDir.exists()) {
            x11UnixDir.listFiles()?.forEach { it.delete() }
        }

        _state.value = ServerState.STOPPED
    }

    fun getServerPid(): Long? = serverThread?.let {

        it.id
    }

    fun isRunning(): Boolean = serverThread?.isAlive == true &&
                               _state.value == ServerState.RUNNING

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
