package dev.pocketlinux.ui.screens.system

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Shortcut
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketlinux.core.Config
import dev.pocketlinux.core.DistroInstaller
import dev.pocketlinux.core.ShortcutUtils.createShortcut
import dev.pocketlinux.data.model.InstalledSystem
import dev.pocketlinux.data.repository.DistroRepository
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SystemManagerScreen(
    onBackClick: () -> Unit,
    onSystemConfig: (String) -> Unit,
    onSystemLaunch: (distroId: String, systemId: String) -> Unit
) {
    val context = LocalContext.current
    val repository = remember { DistroRepository(context) }
    val installer = remember { DistroInstaller(context) }
    val scope = rememberCoroutineScope()
    
    val installedSystems by repository.getInstalledSystems().collectAsState(initial = emptyList())
    
    var systemToDelete by remember { mutableStateOf<InstalledSystem?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("系统管理") },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        if (installedSystems.isEmpty()) {
            // 空状态
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Icon(
                        Icons.Default.Computer,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "暂无已安装的系统",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "返回首页安装您的第一个 Linux 系统",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
            items(
                        installedSystems,
                        key = { it.id },
                        contentType = { "system_card" }
                    ) { system ->
                    SystemCard(
                        system = system,
                        onLaunch = { onSystemLaunch(system.distroId, system.id) },
                        onConfig = { onSystemConfig(system.id) },
                        onCreateShortcut = {
                            createShortcut(context, system)
                            scope.launch {
                                repository.saveInstalledSystem(system.copy(hasShortcut = true))
                            }
                        },
                        onDelete = {
                            systemToDelete = system
                            showDeleteDialog = true
                        }
                    )
                }
            }
        }
    }
    
    // 删除确认对话框
    if (showDeleteDialog && systemToDelete != null) {
        AlertDialog(
            onDismissRequest = { 
                showDeleteDialog = false
                systemToDelete = null
            },
            icon = {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text("确认卸载") },
            text = {
                Text("确定要卸载 \"${systemToDelete?.getDisplayName()}\" 吗？\n\n此操作将删除该系统的所有数据，且无法恢复。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        systemToDelete?.let { system ->
                            scope.launch {
                                val hasSiblingSystem = installedSystems.any {
                                    it.id != system.id && it.distroId == system.distroId
                                }

                                if (!hasSiblingSystem) {
                                    val uninstallResult = installer.uninstall(system.distroId)
                                    if (uninstallResult.isFailure) {
                                        snackbarHostState.showSnackbar(
                                            "卸载失败: ${uninstallResult.exceptionOrNull()?.message ?: "未知错误"}"
                                        )
                                        return@launch
                                    }
                                } else {
                                    val systemDir = Config.getSystemDir(context, system.distroId, system.id)
                                    if (systemDir.exists()) {
                                        val deleted = runCatching { systemDir.deleteRecursively() }.getOrDefault(false)
                                        if (!deleted && systemDir.exists()) {
                                            snackbarHostState.showSnackbar("删除系统文件失败，请重试")
                                            return@launch
                                        }
                                    }
                                }

                                repository.deleteInstalledSystem(system.id)
                                snackbarHostState.showSnackbar(
                                    if (hasSiblingSystem) "系统配置已删除，发行版文件已保留"
                                    else "系统已卸载"
                                )
                            }
                        }
                        showDeleteDialog = false
                        systemToDelete = null
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("卸载")
                }
            },
            dismissButton = {
                TextButton(onClick = { 
                    showDeleteDialog = false
                    systemToDelete = null
                }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun SystemCard(
    system: InstalledSystem,
    onLaunch: () -> Unit,
    onConfig: () -> Unit,
    onCreateShortcut: () -> Unit,
    onDelete: () -> Unit
) {
    val distro = system.getDistro()
    var showMenu by remember { mutableStateOf(false) }
    
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 发行版图标
                Surface(
                    modifier = Modifier.size(56.dp),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface
                ) {
                    distro?.let {
                        Icon(
                            painter = painterResource(id = it.iconRes),
                            contentDescription = it.name,
                            modifier = Modifier
                                .padding(12.dp)
                                .fillMaxSize(),
                            tint = Color.Unspecified
                        )
                    } ?: Icon(
                        Icons.Default.Computer,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(12.dp)
                            .fillMaxSize(),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                
                Spacer(modifier = Modifier.width(16.dp))
                
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = system.getDisplayName(),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    
                    Text(
                        text = distro?.name ?: system.distroId,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // 桌面环境标签
                        AssistChip(
                            onClick = {},
                            label = { 
                                Text(
                                    text = system.desktop.ifEmpty { "终端" },
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            modifier = Modifier.height(24.dp),
                            leadingIcon = {
                                Icon(
                                    Icons.Default.DesktopWindows,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        )
                        
                        // 快捷方式标记
                        if (system.hasShortcut) {
                            AssistChip(
                                onClick = {},
                                label = { 
                                    Text(
                                        text = "快捷方式",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                },
                                modifier = Modifier.height(24.dp),
                                leadingIcon = {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Shortcut,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            )
                        }
                    }
                }
                
                // 更多菜单
                Box {
                    IconButton(onClick = { showMenu = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "更多选项")
                    }
                    
                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("配置") },
                            leadingIcon = { Icon(Icons.Default.Settings, null) },
                            onClick = {
                                showMenu = false
                                onConfig()
                            }
                        )
                        if (!system.hasShortcut) {
                            DropdownMenuItem(
                                text = { Text("创建桌面快捷方式") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.Shortcut, null) },
                                onClick = {
                                    showMenu = false
                                    onCreateShortcut()
                                }
                            )
                        }
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("卸载", color = MaterialTheme.colorScheme.error) },
                            leadingIcon = { 
                                Icon(
                                    Icons.Default.Delete, 
                                    null,
                                    tint = MaterialTheme.colorScheme.error
                                ) 
                            },
                            onClick = {
                                showMenu = false
                                onDelete()
                            }
                        )
                    }
                }
            }
            
            Spacer(modifier = Modifier.height(12.dp))
            
            // 上次使用时间
            system.lastUsedAt?.let { timestamp ->
                Text(
                    text = "上次使用: ${formatTimestamp(timestamp)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
            
            // 启动按钮
            Button(
                onClick = onLaunch,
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
        }
    }
}

private fun formatTimestamp(timestamp: Long): String {
    val now = System.currentTimeMillis()
    val diff = now - timestamp
    
    return when {
        diff < 60_000 -> "刚刚"
        diff < 3600_000 -> "${diff / 60_000} 分钟前"
        diff < 86400_000 -> "${diff / 3600_000} 小时前"
        diff < 604800_000 -> "${diff / 86400_000} 天前"
        else -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(timestamp))
    }
}
