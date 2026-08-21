package dev.pocketlinux.core

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "GpuBridgeManager"

class GpuBridgeManager(private val context: Context) {

    private val _state = MutableStateFlow(GpuState.STOPPED)
    val state: StateFlow<GpuState> = _state.asStateFlow()

    private var virglProcess: Process? = null

    private fun getVirglBinary(): File {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        return File(nativeLibDir, "libvirgl-server.so")
    }

    fun getSocketPath(): File {
        return File(context.cacheDir, "virgl-socket")
    }

    fun isAvailable(): Boolean {
        val binary = getVirglBinary()
        return binary.exists() && binary.canExecute()
    }

    fun getCapability(): GpuCapability = GpuCapabilityProbe.probe()

    suspend fun start(): Result<Unit> = withContext(Dispatchers.IO) {
        if (_state.value == GpuState.RUNNING) {
            Log.d(TAG, "VirGL server already running")
            return@withContext Result.success(Unit)
        }

        val capability = GpuCapabilityProbe.probe()
        if (!capability.supported) {
            Log.w(TAG, "Device GPU does not support virgl: ${capability.reason}")
            Log.i(TAG, "GPU: ${capability.vendor} / ${capability.renderer}")
            _state.value = GpuState.UNSUPPORTED
            return@withContext Result.success(Unit)
        }
        Log.i(TAG, "GPU capability OK: ${capability.vendor} / ${capability.renderer}")

        val binary = getVirglBinary()
        if (!binary.exists()) {
            Log.w(TAG, "VirGL binary not found: ${binary.absolutePath}")
            Log.i(TAG, "GPU bridge not available - binary not bundled yet")
            _state.value = GpuState.UNAVAILABLE
            return@withContext Result.success(Unit)
        }

        try {
            _state.value = GpuState.STARTING

            val socket = getSocketPath()
            if (socket.exists()) {
                socket.delete()
            }

            val processBuilder = ProcessBuilder(
                binary.absolutePath,
                "--use-egl-surfaceless",
                "--socket-path=${socket.absolutePath}"
            )

            val env = processBuilder.environment()
            env["HOME"] = context.filesDir.absolutePath
            env["TMPDIR"] = context.cacheDir.absolutePath
            env["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir

            env["EGL_PLATFORM"] = "surfaceless"

            processBuilder.redirectErrorStream(true)

            val savedGpuPriority = android.os.Process.getThreadPriority(android.os.Process.myTid())
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) } catch (_: Exception) {}
            val process = processBuilder.start()
            try { android.os.Process.setThreadPriority(savedGpuPriority) } catch (_: Exception) {}
            virglProcess = process

            Thread {
                try {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            Log.d(TAG, "VirGL: $line")
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error reading VirGL output", e)
                }
            }.start()

            var attempts = 0
            while (!socket.exists() && attempts < 30) {
                delay(100)
                attempts++
            }

            val exitCode = try {
                process.exitValue()
            } catch (e: IllegalThreadStateException) {
                null
            }

            if (exitCode != null) {
                Log.e(TAG, "VirGL server exited immediately with code: $exitCode")
                _state.value = GpuState.ERROR
                return@withContext Result.failure(Exception("VirGL server exited with code $exitCode"))
            }

            val virglPid = CpuAffinityManager.getProcessPid(process)
            val perfCores = CpuAffinityManager.getPerformanceCores()
            if (virglPid != null && perfCores != null) {
                CpuAffinityManager.setAffinity(virglPid, perfCores)
                Log.d(TAG, "VirGL server pinned to performance cores: [$perfCores]")
            }

            if (socket.exists()) {

                if (socket.canRead()) {
                    Log.i(TAG, "VirGL server started, socket healthy: ${socket.absolutePath}")
                } else {
                    Log.w(TAG, "VirGL socket exists but not readable: ${socket.absolutePath}")
                }
            } else {
                Log.w(TAG, "VirGL server running but socket not yet created")
            }

            _state.value = GpuState.RUNNING
            Result.success(Unit)

        } catch (e: Exception) {
            Log.e(TAG, "Failed to start VirGL server", e)
            _state.value = GpuState.ERROR
            Result.failure(e)
        }
    }

    fun stop() {
        virglProcess?.let { process ->
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    process.destroyForcibly()
                } else {
                    process.destroy()
                }
                Log.i(TAG, "VirGL server stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping VirGL server", e)
            }
        }
        virglProcess = null

        val socket = getSocketPath()
        if (socket.exists()) {
            socket.delete()
        }

        _state.value = GpuState.STOPPED
    }

    fun isRunning(): Boolean {
        val process = virglProcess ?: return false
        return try {
            process.exitValue()
            false
        } catch (e: IllegalThreadStateException) {
            true
        }
    }

    fun getBindMounts(): List<String> = buildList {
        if (_state.value == GpuState.RUNNING) {
            val socket = getSocketPath()
            if (socket.exists()) {
                add("--bind=${socket.absolutePath}:/tmp/.virgl_test")
            }
        }
    }

    fun getEnvironment(): Map<String, String> = buildMap {
        if (_state.value == GpuState.RUNNING) {

            put("GALLIUM_DRIVER", "virpipe")

            put("MESA_GL_VERSION_OVERRIDE", "4.5")
            put("MESA_GLSL_VERSION_OVERRIDE", "450")

            put("MESA_NO_ERROR", "1")

            put("MESA_DISK_CACHE_SINGLE_FILE", "1")

            put("MESA_SHADER_CACHE_DIR", "/root/.cache/mesa_gl_shader_cache")

            put("VIRGL_SOCKET_PATH", "/tmp/.virgl_test")
        }
    }

    fun getDiagnosticInfo(): GpuDiagnosticInfo {
        val capability = GpuCapabilityProbe.probe()
        val binary = getVirglBinary()
        val socket = getSocketPath()
        return GpuDiagnosticInfo(
            deviceSupported = capability.supported,
            gpuVendor = capability.vendor,
            gpuRenderer = capability.renderer,
            eglVersion = capability.eglVersion,
            glesVersion = capability.glesVersion,
            hasSurfacelessContext = capability.hasSurfacelessContext,
            unsupportedReason = capability.reason,
            binaryExists = binary.exists(),
            binaryPath = binary.absolutePath,
            socketExists = socket.exists(),
            socketPath = socket.absolutePath,
            serverRunning = isRunning(),
            currentState = _state.value
        )
    }

    enum class GpuState {
        STOPPED,
        STARTING,
        RUNNING,
        ERROR,
        UNAVAILABLE,

        UNSUPPORTED
    }
}

data class GpuDiagnosticInfo(
    val deviceSupported: Boolean,
    val gpuVendor: String,
    val gpuRenderer: String,
    val eglVersion: String,
    val glesVersion: String,
    val hasSurfacelessContext: Boolean,
    val unsupportedReason: String,
    val binaryExists: Boolean,
    val binaryPath: String,
    val socketExists: Boolean,
    val socketPath: String,
    val serverRunning: Boolean,
    val currentState: GpuBridgeManager.GpuState
) {
    fun toReport(): String = buildString {
        appendLine("=== PocketLinux GPU Diagnostic ===")
        appendLine("Device supported: $deviceSupported")
        appendLine("GPU: $gpuVendor / $gpuRenderer")
        appendLine("EGL: $eglVersion | GLES: $glesVersion")
        appendLine("Surfaceless context: $hasSurfacelessContext")
        if (!deviceSupported) appendLine("Reason: $unsupportedReason")
        appendLine("Binary exists: $binaryExists ($binaryPath)")
        appendLine("Socket exists: $socketExists ($socketPath)")
        appendLine("Server running: $serverRunning")
        appendLine("State: $currentState")
    }
}
