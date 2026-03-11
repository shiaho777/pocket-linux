package dev.pocketlinux.ui.screens.distro

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import dev.pocketlinux.core.FormatUtils.formatSize
import dev.pocketlinux.data.model.DesktopEnvironment
import dev.pocketlinux.data.model.Distro
import dev.pocketlinux.data.model.DistroCatalog
import dev.pocketlinux.data.model.InstallMode
import dev.pocketlinux.data.model.MirrorRegion
import dev.pocketlinux.data.model.MirrorSource
import dev.pocketlinux.data.model.MirrorSources
import dev.pocketlinux.data.repository.DistroRepository

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DistroDetailScreen(
    distroId: String,
    onBackClick: () -> Unit,
    onInstallClick: (String, InstallMode) -> Unit // desktop, installMode
) {
    val context = LocalContext.current
    val repository = remember { DistroRepository(context) }
    val distro = remember { DistroCatalog.all.find { it.id == distroId } }
    
    if (distro == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("发行版未找到")
        }
        return
    }
    
    // 从持久化存储加载上次选择的桌面环境
    val savedDesktop by repository.getLastSelectedDesktop(distroId).collectAsState(initial = null)
    var selectedDesktop by remember(savedDesktop) { 
        mutableStateOf(
            savedDesktop?.let { name ->
                try { DesktopEnvironment.valueOf(name) } catch (e: Exception) { null }
            } ?: distro.defaultDesktop
        )
    }
    
    // 当选择变化时保存
    LaunchedEffect(selectedDesktop) {
        repository.setLastSelectedDesktop(distroId, selectedDesktop.name)
    }
    
    // 镜像源选择对话框
    var showMirrorDialog by remember { mutableStateOf(false) }
    val currentMirror by repository.getMirrorSource().collectAsState(initial = MirrorSources.getDefault())
    val coroutineScope = rememberCoroutineScope()
    
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(distro.name) },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        bottomBar = {
            Surface(
                tonalElevation = 3.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // 始终显示安装按钮，支持多实例安装
                    Button(
                        onClick = { showMirrorDialog = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("安装此系统")
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header card with brand color
            DistroHeaderCard(distro)
            
            // Description card
            DescriptionCard(distro)
            
            // Features card
            FeaturesCard(distro)
            
            // Desktop environment selector with rich info
            DesktopSelector(
                selected = selectedDesktop,
                options = distro.desktopEnvironments,
                onSelect = { selectedDesktop = it }
            )
            
            // Selected desktop details
            if (selectedDesktop != DesktopEnvironment.CLI) {
                DesktopDetailCard(selectedDesktop)
            }
            
            // System requirements
            SystemRequirementsCard(distro, selectedDesktop)
            
            // Package manager info
            PackageManagerCard(distro)
            
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
    
    // 镜像源选择弹窗
    if (showMirrorDialog) {
        MirrorSelectDialog(
            distro = distro,
            selectedDesktop = selectedDesktop,
            currentMirror = currentMirror,
            onDismiss = { showMirrorDialog = false },
            onConfirm = { mirror, installMode ->
                showMirrorDialog = false
                coroutineScope.launch {
                    repository.setMirrorSource(mirror.id)
                }
                onInstallClick(selectedDesktop.name, installMode)
            }
        )
    }
}

@Composable
private fun MirrorSelectDialog(
    distro: Distro,
    selectedDesktop: DesktopEnvironment,
    currentMirror: MirrorSource,
    onDismiss: () -> Unit,
    onConfirm: (MirrorSource, InstallMode) -> Unit
) {
    var selectedMirror by remember { mutableStateOf(currentMirror) }
    val hasPrebuilt = distro.hasPrebuiltImage(selectedDesktop)
    var selectedMode by remember {
        mutableStateOf(if (hasPrebuilt) InstallMode.PREBUILT_DESKTOP else InstallMode.MINIMAL)
    }
    val prebuiltImage = distro.getPrebuiltImage(selectedDesktop)
    
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.CloudDownload, contentDescription = null) },
        title = { Text("选择安装方式") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 安装模式选择（仅当有预构建镜像时显示）
                if (hasPrebuilt && prebuiltImage != null) {
                    Text(
                        text = "安装模式",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )

                    // 快速安装（预构建）
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedMode = InstallMode.PREBUILT_DESKTOP },
                        color = if (selectedMode == InstallMode.PREBUILT_DESKTOP)
                            MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selectedMode == InstallMode.PREBUILT_DESKTOP,
                                onClick = { selectedMode = InstallMode.PREBUILT_DESKTOP }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "快速安装",
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Surface(
                                        shape = MaterialTheme.shapes.extraSmall,
                                        color = MaterialTheme.colorScheme.tertiaryContainer
                                    ) {
                                        Text(
                                            text = "推荐",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = "含 ${selectedDesktop.displayName} 桌面，解压即用 (${formatSize(prebuiltImage.downloadSize)})",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    // 最小安装
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedMode = InstallMode.MINIMAL },
                        color = if (selectedMode == InstallMode.MINIMAL)
                            MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selectedMode == InstallMode.MINIMAL,
                                onClick = { selectedMode = InstallMode.MINIMAL }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "最小安装",
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "仅基础系统 (${formatSize(distro.downloadSize)})，桌面首次启动时在线安装 (需 10-30 分钟)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                } else {
                    Text(
                        text = "下载 ${distro.name} (${formatSize(distro.downloadSize)})",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // 镜像源选择
                Text(
                    text = "下载线路",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                
                MirrorSources.all.forEach { mirror ->
                    val isSelected = mirror.id == selectedMirror.id
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedMirror = mirror },
                        color = if (isSelected)
                            MaterialTheme.colorScheme.primaryContainer
                        else
                            MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = isSelected,
                                onClick = { selectedMirror = mirror }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = mirror.displayName,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium
                                    )
                                    if (mirror.region == MirrorRegion.CHINA) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Surface(
                                            shape = MaterialTheme.shapes.extraSmall,
                                            color = MaterialTheme.colorScheme.tertiaryContainer
                                        ) {
                                            Text(
                                                text = "推荐",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = mirror.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (mirror.fallbackUrls.isNotEmpty()) {
                                    Text(
                                        text = "含 ${mirror.fallbackUrls.size} 条备用线路，自动切换",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(selectedMirror, selectedMode) }) {
                Text("开始安装")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

@Composable
private fun DistroHeaderCard(distro: Distro) {
    val brandColor = Color(distro.brandColor)
    val gradientColors = listOf(
        brandColor.copy(alpha = 0.25f),
        brandColor.copy(alpha = 0.08f)
    )
    
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = Color.Transparent
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(gradientColors),
                    shape = MaterialTheme.shapes.medium
                )
        ) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                modifier = Modifier.size(72.dp),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface
            ) {
                Icon(
                    painter = painterResource(id = distro.iconRes),
                    contentDescription = distro.name,
                    modifier = Modifier
                        .padding(14.dp)
                        .fillMaxSize(),
                    tint = Color.Unspecified
                )
            }
            
            Spacer(modifier = Modifier.width(16.dp))
            
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = distro.name,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    // Version badge
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = brandColor.copy(alpha = 0.2f)
                    ) {
                        Text(
                            text = distro.version,
                            style = MaterialTheme.typography.labelMedium,
                            color = brandColor,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                distro.codename?.let { codename ->
                    Text(
                        text = codename,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                // Tags
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    distro.tags.take(3).forEach { tag ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = brandColor.copy(alpha = 0.12f)
                        ) {
                            Text(
                                text = tag,
                                style = MaterialTheme.typography.labelSmall,
                                color = brandColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun DescriptionCard(distro: Distro) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "关于 ${distro.name}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = distro.longDescription,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
            )
        }
    }
}

@Composable
private fun FeaturesCard(distro: Distro) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "特性亮点",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(12.dp))
            distro.features.forEach { feature ->
                Row(
                    modifier = Modifier.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = Color(distro.brandColor)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = feature,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
    }
}

@Composable
private fun DesktopDetailCard(desktop: DesktopEnvironment) {
    val brandColor = Color(desktop.brandColor)
    
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = brandColor.copy(alpha = 0.1f)
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(id = desktop.iconRes),
                    contentDescription = desktop.displayName,
                    modifier = Modifier.size(32.dp),
                    tint = brandColor
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = desktop.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "最低内存: ${desktop.minRam}MB",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = desktop.description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "包含组件",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(8.dp))
            desktop.features.forEach { feature ->
                Row(
                    modifier = Modifier.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(brandColor)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = feature,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}

@Composable
private fun SystemRequirementsCard(distro: Distro, selectedDesktop: DesktopEnvironment) {
    val totalSize = distro.installedSize + (selectedDesktop.estimatedSize * 1_000_000)
    
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "系统要求",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(12.dp))
            
            RequirementRow(
                icon = Icons.Default.Storage,
                label = "下载大小",
                value = formatSize(distro.downloadSize)
            )
            RequirementRow(
                icon = Icons.Default.Folder,
                label = "安装后大小",
                value = formatSize(totalSize)
            )
            RequirementRow(
                icon = Icons.Default.Memory,
                label = "建议内存",
                value = "${selectedDesktop.minRam}MB+"
            )
            RequirementRow(
                icon = Icons.Default.PhoneAndroid,
                label = "CPU 架构",
                value = distro.architecture.prootName
            )
        }
    }
}

@Composable
private fun RequirementRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    value: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun PackageManagerCard(distro: Distro) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.Terminal,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "包管理器",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
                Text(
                    text = distro.packageManager.name.lowercase(),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )
            }
            TextButton(onClick = { /* TODO: Open website */ }) {
                Text("访问官网")
                Icon(
                    Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(start = 4.dp)
                        .size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun DesktopSelector(
    selected: DesktopEnvironment,
    options: List<DesktopEnvironment>,
    onSelect: (DesktopEnvironment) -> Unit
) {
    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "选择桌面环境",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(12.dp))
            
            options.forEach { desktop ->
                val brandColor = Color(desktop.brandColor)
                val isSelected = selected == desktop
                
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clickable { onSelect(desktop) },
                    shape = MaterialTheme.shapes.medium,
                    color = if (isSelected) brandColor.copy(alpha = 0.1f) 
                           else MaterialTheme.colorScheme.surface,
                    border = if (isSelected) 
                        ButtonDefaults.outlinedButtonBorder.copy(
                            brush = androidx.compose.ui.graphics.SolidColor(brandColor)
                        ) else null
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = { onSelect(desktop) },
                            colors = RadioButtonDefaults.colors(
                                selectedColor = brandColor
                            )
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Icon(
                            painter = painterResource(id = desktop.iconRes),
                            contentDescription = desktop.displayName,
                            modifier = Modifier.size(24.dp),
                            tint = if (isSelected) brandColor else MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = desktop.displayName,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                            )
                            Text(
                                text = if (desktop.estimatedSize > 0) 
                                    "+${desktop.estimatedSize}MB · 内存 ${desktop.minRam}MB+"
                                else "无额外空间需求",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}
