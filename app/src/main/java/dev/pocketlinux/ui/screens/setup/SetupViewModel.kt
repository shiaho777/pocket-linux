package dev.pocketlinux.ui.screens.setup

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketlinux.core.BootstrapManager
import dev.pocketlinux.core.BootstrapState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class SetupViewModel(application: Application) : AndroidViewModel(application) {
    
    private val bootstrapManager = BootstrapManager(application)
    
    private val _uiState = MutableStateFlow(SetupUiState())
    val uiState: StateFlow<SetupUiState> = _uiState.asStateFlow()
    
    init {
        // Check bootstrap state on start
        checkBootstrap()
        
        // Observe bootstrap state changes
        viewModelScope.launch {
            bootstrapManager.state.collect { state ->
                _uiState.update { it.copy(bootstrapState = state) }
                
                // Auto-complete after Ready state
                if (state == BootstrapState.Ready) {
                    delay(1500) // Show success message briefly
                    _uiState.update { it.copy(isComplete = true) }
                }
            }
        }
    }
    
    fun checkBootstrap() {
        val state = bootstrapManager.checkBootstrap()
        _uiState.update { it.copy(bootstrapState = state) }
        
        // If already ready, mark as complete
        if (state == BootstrapState.Ready) {
            _uiState.update { it.copy(isComplete = true) }
        }
    }
    
    fun startSetup() {
        viewModelScope.launch {
            bootstrapManager.installBootstrap()
        }
    }
}

data class SetupUiState(
    val bootstrapState: BootstrapState = BootstrapState.Unknown,
    val isComplete: Boolean = false
)
