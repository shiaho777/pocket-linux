package dev.pocketlinux.core

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class BootstrapManager(private val context: Context) {

    private val _state = MutableStateFlow<BootstrapState>(BootstrapState.Unknown)
    val state: StateFlow<BootstrapState> = _state.asStateFlow()

    fun checkBootstrap(): BootstrapState {

        val prootBinary = Config.getProotBinary(context)

        val state = if (prootBinary.exists() && prootBinary.canExecute()) {
            BootstrapState.Ready
        } else {

            BootstrapState.Error("proot 二进制文件未找到\n请重新安装应用")
        }

        _state.value = state
        return state
    }

    suspend fun installBootstrap(): Result<Unit> = withContext(Dispatchers.IO) {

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

sealed class BootstrapState {
    data object Unknown : BootstrapState()
    data object Ready : BootstrapState()
    data class Error(val message: String) : BootstrapState()

    val needsInstallation: Boolean
        get() = this != Ready
}
