package dev.pocketlinux.ui.screens.distro

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.pocketlinux.data.model.DesktopEnvironment
import dev.pocketlinux.data.model.DistroCatalog
import dev.pocketlinux.data.model.InstalledSystem
import dev.pocketlinux.data.model.InstallMode
import dev.pocketlinux.data.repository.DistroRepository
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
fun DistroInstallScreen(
    distroId: String,
    selectedDesktop: String = "",
    installMode: InstallMode = InstallMode.MINIMAL,
    onBackClick: () -> Unit,
    onInstallComplete: () -> Unit,
    onLaunchClick: (String) -> Unit = {}, // systemId
    onConfigClick: (String) -> Unit = {}, // systemId
    viewModel: InstallViewModel = viewModel()
) {
    val context = LocalContext.current
    val repository = remember { DistroRepository(context) }
    
    val distro = remember { DistroCatalog.all.find { it.id == distroId } }
    val uiState by viewModel.uiState.collectAsState()
    val chineseSupportEnabled by repository.getChineseSupportEnabled().collectAsState(initial = true)
    val gpuAccelerationEnabled by repository.getGpuAccelerationEnabled().collectAsState(initial = true)
    val effectiveDesktop = remember(distroId, selectedDesktop) {
        selectedDesktop
            .takeIf { it.isNotBlank() }
            ?: distro?.defaultDesktop?.name
            ?: DesktopEnvironment.CLI.name
    }
    val installSystemId = rememberSaveable(distroId) { UUID.randomUUID().toString() }
    
    // 系统命名
    var systemName by remember { mutableStateOf("") }
    var savedSystemId by remember { mutableStateOf<String?>(null) }
    var isSaving by remember { mutableStateOf(false) }

    // 防抖保存系统名称
    LaunchedEffect(Unit) {
        snapshotFlow { systemName to savedSystemId }
            .debounce(300)
            .collect { (name, sysId) ->
                sysId?.let { id ->
                    val system = repository.getInstalledSystemOnce(id)
                    system?.let {
                        repository.saveInstalledSystem(
                            it.copy(customName = name.ifEmpty { distro?.name ?: distroId })
                        )
                    }
                }
            }
    }

    // 启动安装
    LaunchedEffect(distroId, effectiveDesktop, installSystemId, installMode) {
        viewModel.startInstall(distroId, effectiveDesktop, installSystemId, installMode)
    }
    
    // 安装完成后自动保存
    LaunchedEffect(uiState.isComplete) {
        if (uiState.isComplete && savedSystemId == null && !isSaving) {
            isSaving = true
            val system = InstalledSystem(
                id = installSystemId,
                distroId = distroId,
                customName = systemName.ifEmpty { distro?.name ?: distroId },
                desktop = effectiveDesktop,
                installedAt = System.currentTimeMillis(),
                lastUsedAt = null,
                hasShortcut = false,
                chineseSupportEnabled = chineseSupportEnabled,
                gpuAccelerationEnabled = gpuAccelerationEnabled
            )
            repository.saveInstalledSystem(system)
            savedSystemId = installSystemId
            isSaving = false
        }
    }
    
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("安装 ${distro?.name ?: ""}") },
                navigationIcon = {
                    if (!uiState.isComplete) {
                        IconButton(onClick = {
                            viewModel.cancelInstall()
                            onBackClick()
                        }) {
                            Icon(Icons.Default.Close, contentDescription = "取消")
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            // Progress indicator with smooth animation
            val animatedProgress by animateFloatAsState(
                targetValue = uiState.progress,
                animationSpec = tween(durationMillis = 600),
                label = "progress"
            )
            
            when {
                uiState.isError -> {
                    Icon(
                        Icons.Filled.Warning,
                        contentDescription = "失败",
                        modifier = Modifier.size(100.dp),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
                uiState.isComplete -> {
                    Icon(
                        Icons.Filled.Check,
                        contentDescription = "完成",
                        modifier = Modifier.size(100.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                else -> {
                    CircularProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier.size(100.dp),
                        strokeWidth = 8.dp
                    )
                }
            }
            
            Spacer(modifier = Modifier.height(24.dp))
            
            // Status text
            Text(
                text = uiState.message,
                style = MaterialTheme.typography.titleLarge,
                color = if (uiState.isError) MaterialTheme.colorScheme.error 
                        else MaterialTheme.colorScheme.onSurface
            )
            
            Spacer(modifier = Modifier.height(8.dp))
            
            // Progress percentage
            AnimatedVisibility(
                visible = !uiState.isComplete && !uiState.isError,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                Text(
                    text = "${(animatedProgress * 100).toInt()}%",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            
            Spacer(modifier = Modifier.height(16.dp))
            
            // Step indicators
            StepIndicator(uiState.step)
            
            Spacer(modifier = Modifier.height(24.dp))
            
            // Action buttons
            when {
                uiState.isComplete -> {
                    // 安装完成界面
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "为系统命名",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            
                            OutlinedTextField(
                                value = systemName,
                                onValueChange = { systemName = it },
                                label = { Text("系统名称") },
                                placeholder = { Text(distro?.name ?: distroId) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                leadingIcon = {
                                    Icon(Icons.Default.Edit, contentDescription = null)
                                }
                            )
                            
                            Text(
                                text = "此名称将显示在系统管理和快速启动中",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    
                    Spacer(modifier = Modifier.height(16.dp))
                    
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // 立即启动
                        Button(
                            onClick = { 
                                savedSystemId?.let { onLaunchClick(it) }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = savedSystemId != null
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("立即启动")
                        }
                        
                        // 进入配置
                        OutlinedButton(
                            onClick = { 
                                savedSystemId?.let { onConfigClick(it) }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = savedSystemId != null
                        ) {
                            Icon(Icons.Default.Settings, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("配置系统")
                        }
                        
                        // 返回首页
                        TextButton(
                            onClick = onInstallComplete,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("返回首页")
                        }
                    }
                }
                uiState.isError -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = onBackClick,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("返回")
                        }
                        Button(
                            onClick = { viewModel.startInstall(distroId, effectiveDesktop, installSystemId) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("重试")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StepIndicator(currentStep: InstallScreenStep) {
    val steps = listOf(
        InstallScreenStep.DOWNLOADING,
        InstallScreenStep.EXTRACTING,
        InstallScreenStep.CONFIGURING,
        InstallScreenStep.COMPLETE
    )
    
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        steps.forEach { step ->
            val isActive = step.ordinal <= currentStep.ordinal
            val isComplete = step.ordinal < currentStep.ordinal
            val isError = currentStep == InstallScreenStep.FAILED && step == currentStep
            
            Surface(
                shape = MaterialTheme.shapes.small,
                color = when {
                    isError -> MaterialTheme.colorScheme.errorContainer
                    isComplete -> MaterialTheme.colorScheme.primary
                    isActive -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.surfaceVariant
                },
                modifier = Modifier.padding(4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isComplete) {
                        Icon(
                            Icons.Filled.Check,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    Text(
                        text = step.displayName,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            isError -> MaterialTheme.colorScheme.onErrorContainer
                            isComplete -> MaterialTheme.colorScheme.onPrimary
                            isActive -> MaterialTheme.colorScheme.onPrimaryContainer
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
        }
    }
}
