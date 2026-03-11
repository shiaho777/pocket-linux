package dev.pocketlinux.ui.screens.system

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Shortcut
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketlinux.core.BackupManager
import dev.pocketlinux.core.DisplayConfigManager
import dev.pocketlinux.core.PortForward
import dev.pocketlinux.core.PortForwardManager
import dev.pocketlinux.core.ShortcutUtils.createShortcut
import dev.pocketlinux.core.StorageManager
import dev.pocketlinux.data.model.DesktopEnvironment
import dev.pocketlinux.data.model.InstalledSystem
import dev.pocketlinux.data.model.ScenePackCatalog
import dev.pocketlinux.data.model.SceneRuntimeStatus
import dev.pocketlinux.data.model.SystemSceneConfig
import dev.pocketlinux.data.repository.DistroRepository
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SystemConfigScreen(
    systemId: String,
    onBackClick: () -> Unit,
    onLaunch: (distroId: String, systemId: String) -> Unit
) {
    val context = LocalContext.current
    val repository = remember { DistroRepository(context) }
    val scope = rememberCoroutineScope()
    
    val backupManager = remember { BackupManager(context) }
    val displayConfigManager = remember { DisplayConfigManager(context) }
    val storageManager = remember { StorageManager(context) }
    val portForwardManager = remember { PortForwardManager() }
    
    val system by repository.getInstalledSystem(systemId).collectAsState(initial = null)
    val sceneConfig by repository.getSystemSceneConfig(systemId).collectAsState(initial = null)
    val sceneRuntimeState by repository.getSystemSceneRuntimeState(systemId).collectAsState(initial = null)
    val backupState by backupManager.backupState.collectAsState()
    val portForwards by portForwardManager.forwards.collectAsState()
    
    // 存储信息
    var systemSize by remember { mutableStateOf<Long?>(null) }
    var downloadCacheSize by remember { mutableStateOf<Long?>(null) }
    var tmpCacheSize by remember { mutableStateOf<Long?>(null) }
    var backupDiskSize by remember { mutableStateOf<Long?>(null) }
    
    // 端口转发对话框
    var showAddPortDialog by remember { mutableStateOf(false) }
    var newHostPort by remember { mutableStateOf("") }
    var newContainerPort by remember { mutableStateOf("") }
    
    var editedName by remember(system) { mutableStateOf(system?.customName ?: "") }
    var selectedDesktop by remember(system) { mutableStateOf(system?.desktop ?: "") }
    var chineseSupport by remember(system) { mutableStateOf(system?.chineseSupportEnabled ?: false) }
    var gpuAcceleration by remember(system) { mutableStateOf(system?.gpuAccelerationEnabled ?: false) }
    var selectedScenePackId by remember(sceneConfig?.scenePackId) {
        mutableStateOf(sceneConfig?.scenePackId ?: "")
    }
    var hasChanges by remember { mutableStateOf(false) }
    
    val snackbarHostState = remember { SnackbarHostState() }

    suspend fun saveSystemConfig(currentSystem: InstalledSystem) {
        repository.saveInstalledSystem(
            currentSystem.copy(
                customName = editedName,
                desktop = selectedDesktop,
                chineseSupportEnabled = chineseSupport,
                gpuAccelerationEnabled = gpuAcceleration
            )
        )

        if (selectedScenePackId.isBlank()) {
            repository.deleteSystemSceneConfig(currentSystem.id)
            repository.deleteSystemSceneRuntimeState(currentSystem.id)
        } else {
            repository.saveSystemSceneConfig(
                SystemSceneConfig(
                    systemId = currentSystem.id,
                    scenePackId = selectedScenePackId,
                    updatedAt = System.currentTimeMillis()
                )
            )
            if (sceneConfig?.scenePackId != selectedScenePackId) {
                repository.deleteSystemSceneRuntimeState(currentSystem.id)
            }
        }
    }
    
    // 加载存储信息
    LaunchedEffect(system?.distroId, system?.id) {
        val currentSystem = system ?: return@LaunchedEffect
        systemSize = storageManager.getSystemDiskUsage(currentSystem.distroId, currentSystem.id)
        downloadCacheSize = storageManager.getDownloadCacheSize()
        tmpCacheSize = storageManager.getTmpCacheSize()
        backupDiskSize = storageManager.getBackupSize()
    }

    // 检测变更
    LaunchedEffect(
        editedName,
        selectedDesktop,
        chineseSupport,
        gpuAcceleration,
        selectedScenePackId,
        sceneConfig?.scenePackId,
        system
    ) {
        val originalScenePackId = sceneConfig?.scenePackId ?: ""
        hasChanges = system?.let {
            editedName != it.customName ||
            selectedDesktop != it.desktop ||
            chineseSupport != it.chineseSupportEnabled ||
            gpuAcceleration != it.gpuAccelerationEnabled ||
            selectedScenePackId != originalScenePackId
        } ?: false
    }

    // 当发行版能力变化时，保证当前桌面配置合法
    LaunchedEffect(system?.distroId, system?.desktop) {
        val currentSystem = system ?: return@LaunchedEffect
        val supported = currentSystem.getDistro()?.desktopEnvironments ?: listOf(DesktopEnvironment.CLI)
        if (supported.none { it.name == selectedDesktop }) {
            selectedDesktop = supported.firstOrNull()?.name ?: DesktopEnvironment.CLI.name
        }
    }
    
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("系统配置") },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (hasChanges) {
                        TextButton(
                            onClick = {
                                system?.let { currentSystem ->
                                    scope.launch {
                                        saveSystemConfig(currentSystem)
                                        snackbarHostState.showSnackbar("配置已保存")
                                        hasChanges = false
                                    }
                                }
                            }
                        ) {
                            Text("保存")
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        system?.let { currentSystem ->
            val distro = currentSystem.getDistro()
            
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // 系统信息卡片
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            modifier = Modifier.size(64.dp),
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surface
                        ) {
                        distro?.let {
                                Icon(
                                    painter = painterResource(id = it.iconRes),
                                    contentDescription = it.name,
                                    modifier = Modifier
                                        .padding(14.dp)
                                        .fillMaxSize(),
                                    tint = Color.Unspecified
                                )
                            } ?: Icon(
                                Icons.Default.Computer,
                                contentDescription = null,
                                modifier = Modifier
                                    .padding(14.dp)
                                    .fillMaxSize(),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        
                        Spacer(modifier = Modifier.width(16.dp))
                        
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = currentSystem.getDisplayName(),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = distro?.name ?: currentSystem.distroId,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                            )
                        }
                    }
                }
                
                // 基本设置
                Text(
                    text = "基本设置",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        // 系统名称
                        OutlinedTextField(
                            value = editedName,
                            onValueChange = { editedName = it },
                            label = { Text("系统名称") },
                            placeholder = { Text(distro?.name ?: currentSystem.distroId) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            leadingIcon = {
                                Icon(Icons.Default.Edit, contentDescription = null)
                            }
                        )
                        
                        Spacer(modifier = Modifier.height(16.dp))
                        
                        // 桌面环境选择
                        Text(
                            text = "桌面环境",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        
                        Spacer(modifier = Modifier.height(8.dp))
                        
                        val supportedDesktops = distro?.desktopEnvironments?.ifEmpty {
                            listOf(DesktopEnvironment.CLI)
                        } ?: listOf(DesktopEnvironment.CLI)

                        supportedDesktops.forEach { desktop ->
                            val value = desktop.name
                            val label = when (desktop) {
                                DesktopEnvironment.CLI -> "仅终端"
                                DesktopEnvironment.XFCE -> "XFCE (轻量)"
                                DesktopEnvironment.LXQT -> "LXQt (超轻量)"
                                DesktopEnvironment.MATE -> "MATE (经典)"
                                DesktopEnvironment.KDE -> "KDE Plasma (现代)"
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = selectedDesktop == value,
                                    onClick = { selectedDesktop = value }
                                )
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(start = 8.dp)
                                )
                            }
                        }
                    }
                }

                // 场景包
                Text(
                    text = "场景包",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "场景包会在会话页提供一键环境初始化和专属快捷命令。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        ScenePackOptionRow(
                            title = "不使用场景包",
                            summary = "保留纯净系统，手动安装所需软件",
                            selected = selectedScenePackId.isBlank(),
                            onSelect = { selectedScenePackId = "" }
                        )

                        ScenePackCatalog.all.forEach { pack ->
                            ScenePackOptionRow(
                                title = "${pack.iconEmoji} ${pack.name}",
                                summary = pack.summary,
                                selected = selectedScenePackId == pack.id,
                                onSelect = { selectedScenePackId = pack.id }
                            )
                        }

                        ScenePackCatalog.getById(selectedScenePackId)?.let { selectedPack ->
                            Spacer(modifier = Modifier.height(10.dp))
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.surface,
                                shape = MaterialTheme.shapes.small
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text(
                                        text = "已选场景能力",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    selectedPack.highlights.take(3).forEach { feature ->
                                        Text(
                                            text = "• $feature",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                }
                            }
                        }

                        val runtimeState = sceneRuntimeState?.takeIf {
                            !selectedScenePackId.isBlank() && it.scenePackId == selectedScenePackId
                        }
                        runtimeState?.let { state ->
                            Spacer(modifier = Modifier.height(10.dp))
                            val statusText = when (state.status) {
                                SceneRuntimeStatus.IDLE -> "场景状态：未初始化"
                                SceneRuntimeStatus.QUEUED -> "场景状态：排队中"
                                SceneRuntimeStatus.INITIALIZING -> "场景状态：初始化中（${state.progress}%）"
                                SceneRuntimeStatus.READY -> "场景状态：已就绪"
                                SceneRuntimeStatus.FAILED -> "场景状态：初始化失败"
                                SceneRuntimeStatus.CANCELLED -> "场景状态：已取消"
                            }
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (state.status == SceneRuntimeStatus.INITIALIZING) {
                                Spacer(modifier = Modifier.height(4.dp))
                                LinearProgressIndicator(
                                    progress = { state.progress / 100f },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            state.message?.takeIf { it.isNotBlank() }?.let { message ->
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.9f)
                                )
                            }
                        }
                    }
                }
                
                // 功能设置
                Text(
                    text = "功能设置",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column {
                        // 中文支持
                        ListItem(
                            headlineContent = { Text("中文支持") },
                            supportingContent = { Text("安装中文字体和输入法") },
                            leadingContent = {
                                Icon(Icons.Default.Translate, contentDescription = null)
                            },
                            trailingContent = {
                                Switch(
                                    checked = chineseSupport,
                                    onCheckedChange = { chineseSupport = it }
                                )
                            }
                        )
                        
                        HorizontalDivider()
                        
                        // GPU 加速
                        ListItem(
                            headlineContent = { Text("GPU 加速") },
                            supportingContent = { Text("启用 VirGL 图形加速 (实验性)") },
                            leadingContent = {
                                Icon(Icons.Default.Memory, contentDescription = null)
                            },
                            trailingContent = {
                                Switch(
                                    checked = gpuAcceleration,
                                    onCheckedChange = { gpuAcceleration = it }
                                )
                            }
                        )
                    }
                }
                
                // 显示设置
                Text(
                    text = "显示设置",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        val autoConfig = remember { displayConfigManager.getAutoDisplayConfig() }

                        Text(
                            text = "分辨率: ${autoConfig.width} x ${autoConfig.height}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "DPI: ${autoConfig.getEffectiveDpi()}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "根据设备屏幕自动优化，启动桌面后自动应用",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // 存储管理
                Text(
                    text = "存储管理",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column {
                        ListItem(
                            headlineContent = { Text("系统占用") },
                            supportingContent = {
                                Text(systemSize?.let { StorageManager.formatSize(it) } ?: "计算中...")
                            },
                            leadingContent = {
                                Icon(Icons.Default.Storage, contentDescription = null)
                            }
                        )

                        HorizontalDivider()

                        ListItem(
                            headlineContent = { Text("下载缓存") },
                            supportingContent = {
                                Text(downloadCacheSize?.let { StorageManager.formatSize(it) } ?: "计算中...")
                            },
                            leadingContent = {
                                Icon(Icons.Default.Download, contentDescription = null)
                            },
                            trailingContent = {
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            storageManager.cleanDownloadCache()
                                            downloadCacheSize = storageManager.getDownloadCacheSize()
                                            snackbarHostState.showSnackbar("下载缓存已清理")
                                        }
                                    },
                                    enabled = (downloadCacheSize ?: 0) > 0
                                ) {
                                    Text("清理")
                                }
                            }
                        )

                        HorizontalDivider()

                        ListItem(
                            headlineContent = { Text("临时文件") },
                            supportingContent = {
                                Text(tmpCacheSize?.let { StorageManager.formatSize(it) } ?: "计算中...")
                            },
                            leadingContent = {
                                Icon(Icons.Default.CleaningServices, contentDescription = null)
                            },
                            trailingContent = {
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            storageManager.cleanTmpCache()
                                            tmpCacheSize = storageManager.getTmpCacheSize()
                                            snackbarHostState.showSnackbar("临时文件已清理")
                                        }
                                    },
                                    enabled = (tmpCacheSize ?: 0) > 0
                                ) {
                                    Text("清理")
                                }
                            }
                        )

                        HorizontalDivider()

                        ListItem(
                            headlineContent = { Text("备份文件") },
                            supportingContent = {
                                Text(backupDiskSize?.let { StorageManager.formatSize(it) } ?: "计算中...")
                            },
                            leadingContent = {
                                Icon(Icons.Default.Save, contentDescription = null)
                            }
                        )
                    }
                }

                // 端口转发
                Text(
                    text = "端口转发",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "将容器内的服务端口映射到 Android 宿主，方便外部访问。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        if (portForwards.isEmpty()) {
                            Text(
                                text = "暂无端口转发规则",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                            )
                        } else {
                            portForwards.forEach { forward ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${forward.hostPort} → ${forward.containerPort}",
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                        Text(
                                            text = if (forward.active) "活跃" else (forward.error ?: "已停止"),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (forward.active) MaterialTheme.colorScheme.primary
                                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Switch(
                                        checked = forward.active,
                                        onCheckedChange = { portForwardManager.toggleForward(forward.id) }
                                    )
                                    IconButton(
                                        onClick = { portForwardManager.removeForward(forward.id) }
                                    ) {
                                        Icon(Icons.Default.Delete, contentDescription = "删除")
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        OutlinedButton(
                            onClick = { showAddPortDialog = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("添加转发")
                        }
                    }
                }

                // 快捷操作
                Text(
                    text = "快捷操作",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column {
                        // 创建桌面快捷方式
                        ListItem(
                            headlineContent = { Text("创建桌面快捷方式") },
                            supportingContent = { 
                                Text(
                                    if (currentSystem.hasShortcut) "已创建" else "在桌面添加启动图标"
                                )
                            },
                            leadingContent = {
                                Icon(Icons.AutoMirrored.Filled.Shortcut, contentDescription = null)
                            },
                            trailingContent = {
                                if (currentSystem.hasShortcut) {
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                } else {
                                    IconButton(
                                        onClick = {
                                            createShortcut(context, currentSystem)
                                            scope.launch {
                                                repository.saveInstalledSystem(
                                                    currentSystem.copy(hasShortcut = true)
                                                )
                                                snackbarHostState.showSnackbar("快捷方式已创建")
                                            }
                                        }
                                    ) {
                                        Icon(Icons.Default.Add, contentDescription = null)
                                    }
                                }
                            }
                        )

                        HorizontalDivider()

                        // 备份系统
                        ListItem(
                            headlineContent = { Text("备份系统") },
                            supportingContent = {
                                Text(
                                    when (backupState) {
                                        is BackupManager.BackupState.InProgress ->
                                            (backupState as BackupManager.BackupState.InProgress).message
                                        is BackupManager.BackupState.Completed -> "备份完成"
                                        is BackupManager.BackupState.Error ->
                                            "备份失败: ${(backupState as BackupManager.BackupState.Error).message}"
                                        else -> "将系统打包为 tar.zst 备份文件"
                                    }
                                )
                            },
                            leadingContent = {
                                Icon(Icons.Default.Save, contentDescription = null)
                            },
                            trailingContent = {
                                val isBackingUp = backupState is BackupManager.BackupState.InProgress
                                IconButton(
                                    onClick = {
                                        scope.launch {
                                            backupManager.backup(
                                                distroId = currentSystem.distroId,
                                                systemId = currentSystem.id
                                            )
                                        }
                                    },
                                    enabled = !isBackingUp
                                ) {
                                    if (isBackingUp) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(24.dp),
                                            strokeWidth = 2.dp
                                        )
                                    } else {
                                        Icon(Icons.Default.Save, contentDescription = null)
                                    }
                                }
                            }
                        )

                        // 备份进度条
                        if (backupState is BackupManager.BackupState.InProgress) {
                            val progress = (backupState as BackupManager.BackupState.InProgress).progress
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
                
                Spacer(modifier = Modifier.height(8.dp))
                
                // 启动按钮
                Button(
                    onClick = {
                        // 先保存更改
                        if (hasChanges) {
                            scope.launch {
                                saveSystemConfig(currentSystem)
                            }
                        }
                        onLaunch(currentSystem.distroId, currentSystem.id)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("启动系统")
                }
                
                Spacer(modifier = Modifier.height(16.dp))
            }
        } ?: run {
            // 加载状态或系统不存在
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        }
    }

    // 添加端口转发对话框
    if (showAddPortDialog) {
        AlertDialog(
            onDismissRequest = { showAddPortDialog = false },
            title = { Text("添加端口转发") },
            text = {
                Column {
                    OutlinedTextField(
                        value = newHostPort,
                        onValueChange = { newHostPort = it.filter { c -> c.isDigit() } },
                        label = { Text("主机端口") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = newContainerPort,
                        onValueChange = { newContainerPort = it.filter { c -> c.isDigit() } },
                        label = { Text("容器端口") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val host = newHostPort.toIntOrNull()
                        val container = newContainerPort.toIntOrNull()
                        if (host != null && container != null && host in 1..65535 && container in 1..65535) {
                            portForwardManager.addForward(host, container)
                            newHostPort = ""
                            newContainerPort = ""
                            showAddPortDialog = false
                        }
                    }
                ) {
                    Text("添加")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddPortDialog = false }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun ScenePackOptionRow(
    title: String,
    summary: String,
    selected: Boolean,
    onSelect: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(
            selected = selected,
            onClick = onSelect
        )
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
