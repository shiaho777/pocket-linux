package dev.pocketlinux.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.pocketlinux.BuildConfig
import dev.pocketlinux.core.Config
import dev.pocketlinux.data.model.MirrorSource
import dev.pocketlinux.data.model.MirrorSources

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBackClick: () -> Unit,
    viewModel: SettingsViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置") },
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
                .verticalScroll(rememberScrollState())
        ) {
            // General settings
            SettingsSection(title = "通用") {
                SettingsItem(
                    icon = Icons.Default.Language,
                    title = "语言",
                    subtitle = "简体中文"
                )
                SettingsItem(
                    icon = Icons.Default.Palette,
                    title = "主题",
                    subtitle = "跟随系统"
                )
                SettingsItem(
                    icon = Icons.Default.Storage,
                    title = "存储位置",
                    subtitle = "内部存储"
                )
            }
            
            // Download settings
            SettingsSection(title = "下载设置") {
                SettingsItem(
                    icon = Icons.Default.CloudDownload,
                    title = "镜像源",
                    subtitle = uiState.currentMirrorSource.displayName,
                    onClick = { viewModel.showMirrorDialog() }
                )
            }
            
            // Linux settings
            SettingsSection(title = "Linux 环境") {
                SettingsItem(
                    icon = Icons.Default.Terminal,
                    title = "默认 Shell",
                    subtitle = Config.DEFAULT_SHELL
                )
                SettingsItem(
                    icon = Icons.Default.Person,
                    title = "默认用户名",
                    subtitle = Config.DEFAULT_USERNAME
                )
                SettingsSwitch(
                    icon = Icons.Default.Translate,
                    title = "中文支持",
                    subtitle = "自动安装中文字体和输入法",
                    checked = uiState.chineseSupportEnabled,
                    onCheckedChange = { viewModel.setChineseSupportEnabled(it) }
                )
            }
            
            // Performance
            SettingsSection(title = "性能") {
                SettingsSwitch(
                    icon = Icons.Default.Speed,
                    title = "GPU 加速",
                    subtitle = "使用 virglrenderer 加速图形",
                    checked = uiState.gpuAccelerationEnabled,
                    onCheckedChange = { viewModel.setGpuAccelerationEnabled(it) }
                )
                SettingsSwitch(
                    icon = Icons.Default.BatterySaver,
                    title = "后台运行",
                    subtitle = "允许 Linux 环境在后台运行",
                    checked = uiState.backgroundRunningEnabled,
                    onCheckedChange = { viewModel.setBackgroundRunningEnabled(it) }
                )
            }
            
            // About
            SettingsSection(title = "关于") {
                SettingsItem(
                    icon = Icons.Default.Info,
                    title = "版本",
                    subtitle = BuildConfig.VERSION_NAME
                )
                SettingsItem(
                    icon = Icons.Default.Code,
                    title = "GitHub",
                    subtitle = "pocketlinux/pocket-linux"
                )
                SettingsItem(
                    icon = Icons.Default.Description,
                    title = "开源许可",
                    subtitle = "Apache 2.0"
                )
            }
            
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
    
    // Mirror source selection dialog
    if (uiState.showMirrorDialog) {
        MirrorSourceDialog(
            currentSource = uiState.currentMirrorSource,
            onDismiss = { viewModel.hideMirrorDialog() },
            onSelect = { source -> viewModel.selectMirrorSource(source) }
        )
    }
}

@Composable
private fun SettingsSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        )
        content()
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
    }
}

@Composable
private fun SettingsItem(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit = {}
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        leadingContent = {
            Icon(icon, contentDescription = null)
        },
        modifier = Modifier.clickable(onClick = onClick)
    )
}

@Composable
private fun SettingsSwitch(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        leadingContent = {
            Icon(icon, contentDescription = null)
        },
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange
            )
        }
    )
}

@Composable
private fun MirrorSourceDialog(
    currentSource: MirrorSource,
    onDismiss: () -> Unit,
    onSelect: (MirrorSource) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择默认下载源") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "安装时也可以单独选择下载源。\n中国加速源含多条备用线路，下载失败时自动切换。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(16.dp))
                
                MirrorSources.all.forEach { mirror ->
                    MirrorSourceItem(
                        mirror = mirror,
                        isSelected = mirror.id == currentSource.id,
                        onClick = { onSelect(mirror) }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}

@Composable
private fun MirrorSourceItem(
    mirror: MirrorSource,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        color = if (isSelected) 
            MaterialTheme.colorScheme.primaryContainer 
        else 
            MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = isSelected,
                onClick = onClick
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = mirror.displayName,
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    text = mirror.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (mirror.fallbackUrls.isNotEmpty()) {
                    Text(
                        text = "含 ${mirror.fallbackUrls.size} 条备用线路",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            if (isSelected) {
                Icon(
                    Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
