package dev.pocketlinux.ui.screens.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketlinux.data.model.MirrorSource
import dev.pocketlinux.data.model.MirrorSources
import dev.pocketlinux.data.repository.DistroRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ViewModel for settings screen
 */
class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val distroRepository = DistroRepository(application)

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        observeSettings()
    }

    private fun observeSettings() {
        viewModelScope.launch {
            combine(
                distroRepository.getMirrorSource(),
                distroRepository.getChineseSupportEnabled(),
                distroRepository.getGpuAccelerationEnabled(),
                distroRepository.getBackgroundRunningEnabled()
            ) { mirror, chineseSupport, gpuAcceleration, backgroundRunning ->
                SettingsUiState(
                    currentMirrorSource = mirror,
                    showMirrorDialog = _uiState.value.showMirrorDialog,
                    chineseSupportEnabled = chineseSupport,
                    gpuAccelerationEnabled = gpuAcceleration,
                    backgroundRunningEnabled = backgroundRunning
                )
            }.collect { state ->
                _uiState.update {
                    state.copy(showMirrorDialog = it.showMirrorDialog)
                }
            }
        }
    }

    fun setChineseSupportEnabled(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(chineseSupportEnabled = enabled)
        viewModelScope.launch { distroRepository.setChineseSupportEnabled(enabled) }
    }

    fun setGpuAccelerationEnabled(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(gpuAccelerationEnabled = enabled)
        viewModelScope.launch { distroRepository.setGpuAccelerationEnabled(enabled) }
    }

    fun setBackgroundRunningEnabled(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(backgroundRunningEnabled = enabled)
        viewModelScope.launch { distroRepository.setBackgroundRunningEnabled(enabled) }
    }

    fun showMirrorDialog() {
        _uiState.update { it.copy(showMirrorDialog = true) }
    }

    fun hideMirrorDialog() {
        _uiState.update { it.copy(showMirrorDialog = false) }
    }

    fun selectMirrorSource(mirror: MirrorSource) {
        viewModelScope.launch {
            distroRepository.setMirrorSource(mirror.id)
            _uiState.update { it.copy(showMirrorDialog = false) }
        }
    }
}

data class SettingsUiState(
    val currentMirrorSource: MirrorSource = MirrorSources.getDefault(),
    val showMirrorDialog: Boolean = false,
    val chineseSupportEnabled: Boolean = true,
    val gpuAccelerationEnabled: Boolean = true,
    val backgroundRunningEnabled: Boolean = true
)
