package dev.pocketlinux.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "GpuBridgeManager"

/**
 * VirGL GPU 加速桥接管理器
 * 
 * 管理 virgl_test_server 进程，将 Linux 容器内的 OpenGL 调用
 * 通过 virglrenderer 转发到 Android 的 GPU 硬件加速。
 * 
 * 工作原理:
 * 1. 在 Android 侧启动 virgl_test_server (创建 Unix socket)
 * 2. socket 通过 PRoot bind mount 映射到 rootfs 内
 * 3. Linux rootfs 内设置 GALLIUM_DRIVER=virpipe 使 Mesa 使用 virgl 驱动
 * 4. OpenGL 调用经 virgl → socket → Android GPU 硬件加速渲染
 */
class GpuBridgeManager(private val context: Context) {

    private val _state = MutableStateFlow(GpuState.STOPPED)
    val state: StateFlow<GpuState> = _state.asStateFlow()

    private var virglProcess: Process? = null

    /**
     * 获取 VirGL server 二进制路径
     * 打包为 native library (libvirgl-server.so) 以绕过 SELinux
     */
    private fun getVirglBinary(): File {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        return File(nativeLibDir, "libvirgl-server.so")
    }

    /**
     * 获取 VirGL socket 路径
     * 使用 cache 目录，这样 PRoot 可以通过 /tmp 绑定访问
     */
    fun getSocketPath(): File {
        return File(context.cacheDir, "virgl-socket")
    }

    /**
     * 检查 VirGL 二进制是否可用
     */
    fun isAvailable(): Boolean {
        val binary = getVirglBinary()
        return binary.exists() && binary.canExecute()
    }

    /**
     * 启动 VirGL 渲染服务
     */
    suspend fun start(): Result<Unit> = withContext(Dispatchers.IO) {
        if (_state.value == GpuState.RUNNING) {
            Log.d(TAG, "VirGL server already running")
            return@withContext Result.success(Unit)
        }

        val binary = getVirglBinary()
        if (!binary.exists()) {
            Log.w(TAG, "VirGL binary not found: ${binary.absolutePath}")
            Log.i(TAG, "GPU bridge not available - binary not bundled yet")
            _state.value = GpuState.UNAVAILABLE
            return@withContext Result.success(Unit)
        }

        try {
            _state.value = GpuState.STARTING

            // 清理旧的 socket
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
            // EGL 配置 - 使用 Android 的 EGL 实现
            env["EGL_PLATFORM"] = "surfaceless"

            processBuilder.redirectErrorStream(true)
            val process = processBuilder.start()
            virglProcess = process

            // 后台读取日志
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

            // 等待 socket 创建
            var attempts = 0
            while (!socket.exists() && attempts < 30) {
                Thread.sleep(100)
                attempts++
            }

            // 检查进程状态
            val exitCode = try {
                process.exitValue()
            } catch (e: IllegalThreadStateException) {
                null // 仍在运行
            }

            if (exitCode != null) {
                Log.e(TAG, "VirGL server exited immediately with code: $exitCode")
                _state.value = GpuState.ERROR
                return@withContext Result.failure(Exception("VirGL server exited with code $exitCode"))
            }

            if (socket.exists()) {
                Log.i(TAG, "VirGL server started, socket: ${socket.absolutePath}")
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

    /**
     * 停止 VirGL 服务
     */
    fun stop() {
        virglProcess?.let { process ->
            try {
                process.destroy()
                Log.i(TAG, "VirGL server stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping VirGL server", e)
            }
        }
        virglProcess = null

        // 清理 socket 文件
        val socket = getSocketPath()
        if (socket.exists()) {
            socket.delete()
        }

        _state.value = GpuState.STOPPED
    }

    /**
     * 检查 VirGL server 是否正在运行
     */
    fun isRunning(): Boolean {
        val process = virglProcess ?: return false
        return try {
            process.exitValue()
            false
        } catch (e: IllegalThreadStateException) {
            true
        }
    }

    /**
     * 获取 GPU 加速相关的 PRoot bind mount 参数
     * 将 virgl socket 映射到 rootfs 内的 /tmp/virgl-socket
     */
    fun getBindMounts(): List<String> = buildList {
        if (_state.value == GpuState.RUNNING) {
            val socket = getSocketPath()
            if (socket.exists()) {
                add("--bind=${socket.absolutePath}:/tmp/.virgl_test")
            }
        }
    }

    /**
     * 获取 GPU 加速相关的环境变量
     * 设置 Mesa 使用 virgl 驱动
     */
    fun getEnvironment(): Map<String, String> = buildMap {
        if (_state.value == GpuState.RUNNING) {
            // Mesa virgl driver
            put("GALLIUM_DRIVER", "virpipe")
            // Override GL version for better compatibility
            put("MESA_GL_VERSION_OVERRIDE", "4.0")
            // 禁用 Mesa shader cache (在 PRoot 中可能有问题)
            put("MESA_SHADER_CACHE_DISABLE", "true")
            // VirGL socket 路径 (rootfs 内的路径)
            put("VIRGL_SOCKET_PATH", "/tmp/.virgl_test")
        }
    }

    enum class GpuState {
        STOPPED,
        STARTING,
        RUNNING,
        ERROR,
        UNAVAILABLE
    }
}
