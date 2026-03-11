package dev.pocketlinux.ui.screens.setup

import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketlinux.core.Config
import dev.pocketlinux.core.DesktopSetupExecutor
import dev.pocketlinux.data.model.DesktopEnvironment
import dev.pocketlinux.data.model.InstalledSystem
import dev.pocketlinux.data.repository.DistroRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private const val TAG = "DesktopSetupScreen"

/**
 * Desktop setup states
 */
enum class DesktopSetupStep {
    CHECKING,              // 检查系统状态
    READY_TO_INSTALL,      // 准备安装桌面环境
    INSTALLING,            // 正在安装
    COMPLETED,             // 安装完成
    ERROR                  // 出错
}

/**
 * Screen for setting up desktop environment on first run
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DesktopSetupScreen(
    distroId: String,
    systemId: String? = null,
    onSetupComplete: () -> Unit,
    onBackClick: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val repository = remember { DistroRepository(context) }
    val setupExecutor = remember { DesktopSetupExecutor(context) }
    
    // 加载已安装系统信息
    var installedSystem by remember { mutableStateOf<InstalledSystem?>(null) }
    var setupStep by remember { mutableStateOf(DesktopSetupStep.CHECKING) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var logOutput by remember { mutableStateOf("") }
    var installProgress by remember { mutableStateOf(0f) }
    
    val effectiveSystemId = systemId ?: installedSystem?.id

    // Check if setup is already complete
    val rootfsDir = remember(distroId, effectiveSystemId) {
        Config.resolveRootfsDir(context, distroId, effectiveSystemId)
    }
    val setupMarkerFile = remember(distroId) { 
        File(rootfsDir, "root/.pocketlinux_setup_complete") 
    }
    
    LaunchedEffect(systemId, distroId) {
        // Load installed system info
        installedSystem = if (systemId != null) {
            repository.getInstalledSystemOnce(systemId)
        } else {
            repository.getInstalledSystemByDistroId(distroId)
        }
        
        // Check setup status
        val system = installedSystem
        if (system == null) {
            setupStep = DesktopSetupStep.ERROR
            errorMessage = "找不到已安装的系统信息"
            return@LaunchedEffect
        }
        
        val desktop = system.getDesktopEnvironment()
        
        // If CLI mode, skip setup
        if (desktop == DesktopEnvironment.CLI) {
            Log.d(TAG, "CLI mode, skipping desktop setup")
            onSetupComplete()
            return@LaunchedEffect
        }
        
        // Check if setup already complete
        if (setupMarkerFile.exists()) {
            Log.d(TAG, "Desktop setup already complete, skipping")
            onSetupComplete()
            return@LaunchedEffect
        }
        
        // 内嵌 X11 compositor — 无需外部 Termux:X11
        setupStep = DesktopSetupStep.READY_TO_INSTALL
    }
    
    // Start installation function
    fun startInstallation() {
        if (installedSystem == null) return
        
        scope.launch {
            setupStep = DesktopSetupStep.INSTALLING
            logOutput = "正在准备安装环境...\n"
            installProgress = 0.05f
            
            val result = setupExecutor.runSetup(
                distroId = distroId,
                systemId = effectiveSystemId,
                environment = emptyMap()
            ) { update ->
                installProgress = update.progress
                logOutput = update.logOutput
            }

            if (result.isSuccess) {
                setupStep = DesktopSetupStep.COMPLETED
                installProgress = 1.0f
                logOutput = "桌面环境安装完成！\n\n即将进入桌面..."
            } else {
                setupStep = DesktopSetupStep.ERROR
                errorMessage = result.exceptionOrNull()?.message ?: "安装失败"
                }
        }
    }
    
    // Auto-navigate after completion
    LaunchedEffect(setupStep) {
        if (setupStep == DesktopSetupStep.COMPLETED) {
            delay(2000)
            onSetupComplete()
        }
    }
    
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("桌面环境设置") },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            when (setupStep) {
                DesktopSetupStep.CHECKING -> {
                    CircularProgressIndicator()
                    Spacer(modifier = Modifier.height(16.dp))
                    Text("检查系统状态...")
                }
                
                DesktopSetupStep.READY_TO_INSTALL -> {
                    ReadyToInstallCard(
                        system = installedSystem,
                        onStartInstall = { startInstallation() }
                    )
                }
                
                DesktopSetupStep.INSTALLING -> {
                    InstallingCard(
                        progress = installProgress,
                        logOutput = logOutput
                    )
                }
                
                DesktopSetupStep.COMPLETED -> {
                    CompletedCard()
                }
                
                DesktopSetupStep.ERROR -> {
                    ErrorCard(
                        message = errorMessage ?: "未知错误",
                        onRetry = { setupStep = DesktopSetupStep.READY_TO_INSTALL },
                        onBack = onBackClick
                    )
                }
            }
        }
    }
}


@Composable
private fun ReadyToInstallCard(
    system: InstalledSystem?,
    onStartInstall: () -> Unit
) {
    val desktop = system?.getDesktopEnvironment() ?: DesktopEnvironment.XFCE
    val distroName = system?.getDisplayName() ?: "Linux"
    
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                Icons.Default.Settings,
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = Color(desktop.brandColor)
            )
            
            Spacer(modifier = Modifier.height(16.dp))
            
            Text(
                text = "准备安装桌面环境",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            
            Spacer(modifier = Modifier.height(12.dp))
            
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    InfoRow("系统", distroName)
                    InfoRow("桌面环境", desktop.displayName)
                    InfoRow("预计大小", "${desktop.estimatedSize}MB")
                    InfoRow("建议内存", "${desktop.minRam}MB+")
                }
            }
            
            Spacer(modifier = Modifier.height(16.dp))
            
            Text(
                text = "安装时间约 5-15 分钟\n取决于网络速度和设备性能",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            
            Spacer(modifier = Modifier.height(24.dp))
            
            Button(
                onClick = onStartInstall,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("开始安装")
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun InstallingCard(
    progress: Float,
    logOutput: String
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.size(80.dp),
                    strokeWidth = 6.dp,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
                Text(
                    text = "${(progress * 100).toInt()}%",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
            
            Spacer(modifier = Modifier.height(16.dp))
            
            Text(
                text = "正在安装桌面环境",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            
            Spacer(modifier = Modifier.height(8.dp))
            
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(),
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
            
            Spacer(modifier = Modifier.height(16.dp))
            
            // Log output
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp),
                color = Color(0xFF1E1E1E),
                shape = MaterialTheme.shapes.small
            ) {
                Column(
                    modifier = Modifier
                        .padding(12.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = logOutput,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFF00FF00)
                    )
                }
            }
            
            Spacer(modifier = Modifier.height(12.dp))
            
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "请勿关闭应用或锁屏",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun CompletedCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                Icons.Default.Check,
                contentDescription = null,
                modifier = Modifier.size(80.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            
            Spacer(modifier = Modifier.height(16.dp))
            
            Text(
                text = "安装完成！",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )
            
            Spacer(modifier = Modifier.height(8.dp))
            
            Text(
                text = "桌面环境已成功安装",
                style = MaterialTheme.typography.bodyLarge
            )
            
            Spacer(modifier = Modifier.height(16.dp))
            
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "正在启动桌面...",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                )
            }
        }
    }
}

@Composable
private fun ErrorCard(
    message: String,
    onRetry: () -> Unit,
    onBack: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                Icons.Default.Error,
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.error
            )
            
            Spacer(modifier = Modifier.height(16.dp))
            
            Text(
                text = "安装失败",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            
            Spacer(modifier = Modifier.height(8.dp))
            
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
            )
            
            Spacer(modifier = Modifier.height(24.dp))
            
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onBack,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("返回")
                }
                
                Button(
                    onClick = onRetry,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("重试")
                }
            }
        }
    }
}
