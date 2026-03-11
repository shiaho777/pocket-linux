package dev.pocketlinux.core

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * Manages Termux bootstrap packages (proot, tar, etc.)
 */
class BootstrapManager(private val context: Context) {

    private val _state = MutableStateFlow<BootstrapState>(BootstrapState.Unknown)
    val state: StateFlow<BootstrapState> = _state.asStateFlow()

    /**
     * Check if bootstrap is installed and up to date
     * proot 已经打包在 APK 中，只需检查它是否存在
     */
    fun checkBootstrap(): BootstrapState {
        // proot 已经打包在 APK 的 native library 目录中
        val prootBinary = Config.getProotBinary(context)
        
        val state = if (prootBinary.exists() && prootBinary.canExecute()) {
            BootstrapState.Ready
        } else {
            // 这种情况不应该发生，因为 proot 打包在 APK 中
            BootstrapState.Error("proot 二进制文件未找到\n请重新安装应用")
        }

        _state.value = state
        return state
    }

    /**
     * Install or update bootstrap
     * proot 已经打包在 APK 中，不需要下载
     */
    suspend fun installBootstrap(): Result<Unit> = withContext(Dispatchers.IO) {
        // proot 已经打包在 APK 中，只需检查它是否存在
        val prootBinary = Config.getProotBinary(context)
        
        if (prootBinary.exists() && prootBinary.canExecute()) {
            _state.value = BootstrapState.Ready
            Result.success(Unit)
        } else {
            _state.value = BootstrapState.Error("proot 二进制文件未找到\n请重新安装应用")
            Result.failure(Exception("proot binary not found"))
        }
    }
}

/**
 * Bootstrap installation state
 * proot is bundled in APK, so only Unknown/Ready/Error are possible.
 */
sealed class BootstrapState {
    data object Unknown : BootstrapState()
    data object Ready : BootstrapState()
    data class Error(val message: String) : BootstrapState()

    val needsInstallation: Boolean
        get() = this != Ready
}
