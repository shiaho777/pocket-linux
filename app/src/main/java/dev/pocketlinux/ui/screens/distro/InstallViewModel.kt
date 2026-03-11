package dev.pocketlinux.ui.screens.distro

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketlinux.core.DistroInstaller
import dev.pocketlinux.core.InstallState
import dev.pocketlinux.data.model.DesktopEnvironment
import dev.pocketlinux.data.model.DistroCatalog
import dev.pocketlinux.data.model.InstallMode
import dev.pocketlinux.data.repository.DistroRepository
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 安装界面 ViewModel
 */
class InstallViewModel(application: Application) : AndroidViewModel(application) {

    private val installer = DistroInstaller(application)
    private val repository = DistroRepository(application)

    private val _uiState = MutableStateFlow(InstallUiState())
    val uiState: StateFlow<InstallUiState> = _uiState.asStateFlow()

    private var currentDistroName: String = ""
    private var installJob: Job? = null

    init {
        viewModelScope.launch {
            installer.installState.collect { state ->
                _uiState.update { current ->
                    when (state) {
                        is InstallState.Idle -> current.copy(
                            step = InstallScreenStep.PREPARING,
                            progress = 0f,
                            message = "准备中..."
                        )
                        is InstallState.Downloading -> current.copy(
                            step = InstallScreenStep.DOWNLOADING,
                            progress = state.progress,
                            message = state.hint ?: "正在下载 $currentDistroName..."
                        )
                        is InstallState.Extracting -> current.copy(
                            step = InstallScreenStep.EXTRACTING,
                            progress = state.progress,
                            message = "正在解压文件..."
                        )
                        is InstallState.Configuring -> current.copy(
                            step = InstallScreenStep.CONFIGURING,
                            progress = 0.9f,
                            message = state.message
                        )
                        is InstallState.Completed -> current.copy(
                            step = InstallScreenStep.COMPLETE,
                            progress = 1f,
                            message = "安装完成！",
                            isComplete = true
                        )
                        is InstallState.Error -> current.copy(
                            step = InstallScreenStep.FAILED,
                            progress = 0f,
                            message = state.message,
                            isError = true
                        )
                        is InstallState.Cancelled -> current.copy(
                            step = InstallScreenStep.FAILED,
                            progress = 0f,
                            message = "已取消",
                            isError = true
                        )
                    }
                }
            }
        }
    }

    /**
     * 开始安装
     */
    fun startInstall(
        distroId: String,
        selectedDesktop: String? = null,
        systemId: String? = null,
        installMode: InstallMode = InstallMode.MINIMAL
    ) {
        val distro = DistroCatalog.all.find { it.id == distroId } ?: return
        currentDistroName = distro.name
        val desktop = selectedDesktop
            ?.takeIf { it.isNotBlank() }
            ?.let {
                runCatching { DesktopEnvironment.valueOf(it) }
                    .getOrDefault(distro.defaultDesktop)
            }
            ?: distro.defaultDesktop

        if (installJob?.isActive == true) {
            installer.cancel()
            installJob?.cancel()
        }
        installJob = viewModelScope.launch {
            val chineseSupportEnabled = repository.getChineseSupportEnabled().first()
            val mirrorSource = repository.getMirrorSource().first()
            installer.install(
                distro = distro,
                desktop = desktop,
                configureChineseSupport = chineseSupportEnabled,
                mirrorSource = mirrorSource,
                systemId = systemId,
                installMode = installMode
            )
        }
    }

    /**
     * 取消安装
     */
    fun cancelInstall() {
        installJob?.cancel()
        installer.cancel()
    }

    override fun onCleared() {
        super.onCleared()
        installJob?.cancel()
        installer.cancel()
    }
}

/**
 * 安装 UI 状态
 */
data class InstallUiState(
    val step: InstallScreenStep = InstallScreenStep.PREPARING,
    val progress: Float = 0f,
    val message: String = "",
    val isComplete: Boolean = false,
    val isError: Boolean = false
)

/**
 * 安装步骤
 */
enum class InstallScreenStep(val displayName: String) {
    PREPARING("准备"),
    DOWNLOADING("下载"),
    EXTRACTING("解压"),
    CONFIGURING("配置"),
    COMPLETE("完成"),
    FAILED("失败")
}
