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

/**
 * X11 显示管理器
 *
 * 使用内嵌的 X11 compositor（通过 [X11NativeRenderer] JNI）替代
 * 外部 Termux:X11 应用。桌面画面直接渲染在 app 内的 [X11SurfaceView] 中。
 */
class X11DisplayManager(private val context: Context) {

    private val _state = MutableStateFlow(DisplayState.DISCONNECTED)
    val state: StateFlow<DisplayState> = _state.asStateFlow()

    private val _displayNumber = MutableStateFlow<Int?>(null)
    val displayNumber: StateFlow<Int?> = _displayNumber.asStateFlow()

    /**
     * 获取 X11 socket 目录 (proot 内绑定到 /tmp)
     */
    fun getX11SocketDir(): File {
        return context.cacheDir
    }

    /**
     * 启动内嵌 X11 compositor。
     *
     * 通过 JNI 初始化 native X server，创建 Unix socket 供 proot 内的
     * X11 客户端连接。帧缓冲将渲染到 [X11SurfaceView] 提供的 Surface。
     *
     * @param displayNumber X11 显示号
     * @param rootfsPath rootfs 路径（用于 XKB 配置，可选）
     */
    suspend fun startDisplayWithSocket(
        displayNumber: Int = 0,
        @Suppress("UNUSED_PARAMETER") rootfsPath: File? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            _state.value = DisplayState.CONNECTING

            // 确保 socket 目录存在
            val socketDir = getX11SocketDir()
            val x11UnixDir = File(socketDir, ".X11-unix")
            x11UnixDir.mkdirs()

            // 清理旧的 socket 文件
            val socketFile = File(x11UnixDir, "X$displayNumber")
            if (socketFile.exists()) {
                socketFile.delete()
            }

            Log.d(TAG, "Starting embedded X11 compositor, socket dir: ${socketDir.absolutePath}")

            // 初始化 native compositor
            if (X11NativeRenderer.isLoaded) {
                val ok = X11NativeRenderer.nativeInit(socketDir.absolutePath, displayNumber)
                if (!ok) {
                    _state.value = DisplayState.ERROR
                    return@withContext Result.failure(Exception("Native X11 compositor init failed"))
                }
            } else {
                Log.w(TAG, "Native X11 library not loaded — running in stub mode")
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

    /**
     * 停止 X11 显示
     */
    fun stopDisplay() {
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeDestroy()
        }
        _state.value = DisplayState.DISCONNECTED
        _displayNumber.value = null
    }

    /**
     * 检查内嵌 X11 compositor 是否可用。
     *
     * 当 native 库已加载时始终返回 true（不再依赖外部包）。
     */
    fun isX11Available(): Boolean = X11NativeRenderer.isLoaded

    /**
     * 获取 DISPLAY 环境变量值
     */
    fun getDisplayEnv(): String? {
        return displayNumber.value?.let { ":$it" }
    }

    /**
     * 获取 X11 相关环境变量
     */
    fun getX11Environment(): Map<String, String> {
        val env = mutableMapOf<String, String>()

        displayNumber.value?.let { display ->
            env["DISPLAY"] = ":$display"
            env["PULSE_SERVER"] = "tcp:127.0.0.1:4713"
        }

        return env
    }

    enum class DisplayState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        ERROR
    }
}
