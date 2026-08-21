package dev.pocketlinux.ui.screens.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketlinux.core.BootstrapManager
import dev.pocketlinux.core.BootstrapState
import dev.pocketlinux.core.FormatUtils.formatSize
import dev.pocketlinux.data.model.DesktopEnvironment
import dev.pocketlinux.data.model.InstalledSystem
import dev.pocketlinux.data.model.ScenePackCatalog
import dev.pocketlinux.data.model.SceneRuntimeStatus
import dev.pocketlinux.data.repository.DistroRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onInstallNewClick: () -> Unit,
    onSystemManagerClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onSystemLaunch: (distroId: String, systemId: String) -> Unit,
    onSceneTaskCenterClick: () -> Unit,

    onAppModeClick: (distroId: String, systemId: String) -> Unit = { _, _ -> }
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember { DistroRepository(context) }
    val bootstrapManager = remember { BootstrapManager(context) }

    val bootstrapState by bootstrapManager.state.collectAsState()
    var isInstallingBootstrap by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        bootstrapManager.checkBootstrap()
    }

    val needsBootstrap = bootstrapState.needsInstallation || bootstrapState == BootstrapState.Unknown

    val installedSystems by repository.getInstalledSystems().collectAsState(initial = emptyList())
    val recentSystems by repository.getRecentSystems(3).collectAsState(initial = emptyList())
    val sceneConfigs by repository.getSystemSceneConfigs().collectAsState(initial = emptyList())
    val sceneRuntimeStates by repository.getSystemSceneRuntimeStates().collectAsState(initial = emptyList())
    val installedSystemIds = remember(installedSystems) { installedSystems.map { it.id }.toSet() }
    val sceneConfigBySystem = remember(sceneConfigs) {
        sceneConfigs.associateBy { it.systemId }
    }
    val sceneConfiguredCount = remember(installedSystems, sceneConfigBySystem) {
        installedSystems.count { system ->
            !sceneConfigBySystem[system.id]?.scenePackId.isNullOrBlank()
        }
    }
    val scenePendingCount = (installedSystems.size - sceneConfiguredCount).coerceAtLeast(0)
    val topSceneUsage = remember(installedSystems, sceneConfigBySystem) {
        installedSystems
            .mapNotNull { system ->
                sceneConfigBySystem[system.id]?.scenePackId
                    ?.let { ScenePackCatalog.getById(it)?.name }
            }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(2)
            .joinToString(" / ") { "${it.key} ×${it.value}" }
    }
    val sceneInitializingCount = remember(sceneRuntimeStates, installedSystemIds) {
        sceneRuntimeStates.count {
            it.systemId in installedSystemIds && it.status == SceneRuntimeStatus.INITIALIZING
        }
    }
    val sceneQueuedCount = remember(sceneRuntimeStates, installedSystemIds) {
        sceneRuntimeStates.count {
            it.systemId in installedSystemIds && it.status == SceneRuntimeStatus.QUEUED
        }
    }
    val sceneFailedCount = remember(sceneRuntimeStates, installedSystemIds) {
        sceneRuntimeStates.count {
            it.systemId in installedSystemIds && it.status == SceneRuntimeStatus.FAILED
        }
    }
    val totalDiskUsage by produceState(initialValue = 0L, installedSystems) {
        value = withContext(Dispatchers.IO) { repository.getTotalDiskUsage() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "PocketLinux",
                        fontWeight = FontWeight.Bold
                    )
                },
                actions = {
                    IconButton(onClick = onSettingsClick) {
                        Icon(Icons.Default.Settings, contentDescription = "设置")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {

            item(contentType = "welcome") {
                WelcomeCard()
            }

            if (needsBootstrap) {
                item(contentType = "bootstrap") {
                    BootstrapSetupCard(
                        state = bootstrapState,
                        isInstalling = isInstallingBootstrap,
                        onInstallClick = {
                            isInstallingBootstrap = true
                            scope.launch {
                                bootstrapManager.installBootstrap()
                                isInstallingBootstrap = false
                            }
                        }
                    )
                }
            }

            if (recentSystems.isNotEmpty()) {
                item(contentType = "section_title") {
                    SectionTitle(text = "快速启动", icon = Icons.Default.FlashOn)
                }

                item(contentType = "quick_launch") {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(recentSystems, key = { it.id }) { system ->
                            val sceneName = sceneConfigBySystem[system.id]
                                ?.scenePackId
                                ?.let { ScenePackCatalog.getById(it)?.name }
                            QuickLaunchCard(
                                system = system,
                                sceneName = sceneName,
                                onClick = { onSystemLaunch(system.distroId, system.id) },
                                onAppModeClick = { onAppModeClick(system.distroId, system.id) }
                            )
                        }
                    }
                }
            }

            item(contentType = "section_title") {
                SectionTitle(text = "功能", icon = Icons.Default.Apps)
            }

            item(contentType = "functions") {
                Column(
                    modifier = Modifier.animateContentSize(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {

                    FunctionCard(
                        icon = Icons.Default.Add,
                        title = "安装新系统",
                        description = "选择并安装 Linux 发行版",
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        onClick = onInstallNewClick
                    )

                    FunctionCard(
                        icon = Icons.Default.Folder,
                        title = "系统管理",
                        description = "管理已安装的 ${installedSystems.size} 个系统",
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        onClick = onSystemManagerClick,
                        badge = if (installedSystems.isNotEmpty()) installedSystems.size.toString() else null
                    )

                    FunctionCard(
                        icon = Icons.Default.Schedule,
                        title = "场景任务中心",
                        description = "统一查看排队、执行与失败重试任务",
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        onClick = onSceneTaskCenterClick,
                        badge = if (sceneQueuedCount > 0) sceneQueuedCount.toString() else null
                    )
                }
            }

            if (installedSystems.isNotEmpty()) {
                item(contentType = "section_title") {
                    SectionTitle(text = "状态概览", icon = Icons.Default.Analytics)
                }

                item(contentType = "status") {
                    StatusOverviewCard(
                        systemCount = installedSystems.size,
                        diskUsage = totalDiskUsage
                    )
                }

                item(contentType = "scene_overview") {
                    SceneOverviewCard(
                        configuredCount = sceneConfiguredCount,
                        pendingCount = scenePendingCount,
                        queuedCount = sceneQueuedCount,
                        initializingCount = sceneInitializingCount,
                        failedCount = sceneFailedCount,
                        topSceneUsage = topSceneUsage
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun SceneOverviewCard(
    configuredCount: Int,
    pendingCount: Int,
    queuedCount: Int,
    initializingCount: Int,
    failedCount: Int,
    topSceneUsage: String
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "场景工作区",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "已配置 $configuredCount 个系统，待配置 $pendingCount 个",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
            if (queuedCount > 0 || initializingCount > 0 || failedCount > 0) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "排队中 $queuedCount 个，初始化中 $initializingCount 个，失败 $failedCount 个",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.9f)
                )
            }
            if (topSceneUsage.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "热门场景：$topSceneUsage",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.9f)
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(
    text: String,
    icon: ImageVector
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(vertical = 4.dp)
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(20.dp)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.primary)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun WelcomeCard() {
    val gradientColors = listOf(
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.tertiary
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
                    modifier = Modifier.size(52.dp),
                    shape = MaterialTheme.shapes.medium,
                    color = Color.White.copy(alpha = 0.2f)
                ) {
                    Icon(
                        Icons.Default.Terminal,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(12.dp)
                            .fillMaxSize(),
                        tint = Color.White
                    )
                }
                Spacer(modifier = Modifier.width(16.dp))
                Column {
                    Text(
                        text = "PocketLinux",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(
                        text = "口袋里的完整 Linux 桌面",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.85f)
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickLaunchCard(
    system: InstalledSystem,
    sceneName: String?,
    onClick: () -> Unit,
    onAppModeClick: (() -> Unit)? = null
) {
    val distro = system.getDistro()

    Card(
        modifier = Modifier
            .width(160.dp)
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {

            Surface(
                modifier = Modifier.size(48.dp),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface
            ) {
                distro?.let {
                    Icon(
                        painter = painterResource(id = it.iconRes),
                        contentDescription = it.name,
                        modifier = Modifier
                            .padding(10.dp)
                            .fillMaxSize(),
                        tint = Color.Unspecified
                    )
                } ?: Icon(
                    Icons.Default.Computer,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(10.dp)
                        .fillMaxSize(),
                    tint = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = system.getDisplayName(),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Text(
                text = distro?.name ?: system.distroId,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            sceneName?.let { name ->
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "场景：$name",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = onClick,
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Icon(
                    Icons.Default.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("启动", style = MaterialTheme.typography.labelMedium)
            }

            if (onAppModeClick != null && system.getDesktopEnvironment() != DesktopEnvironment.CLI) {
                OutlinedButton(
                    onClick = onAppModeClick,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("📦 应用模式", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun FunctionCard(
    icon: ImageVector,
    title: String,
    description: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
    badge: String? = null
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                modifier = Modifier.size(48.dp),
                shape = MaterialTheme.shapes.medium,
                color = contentColor.copy(alpha = 0.2f)
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(12.dp)
                        .fillMaxSize(),
                    tint = contentColor
                )
            }

            Spacer(modifier = Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = contentColor,
                        fontWeight = FontWeight.SemiBold
                    )
                    badge?.let {
                        Spacer(modifier = Modifier.width(8.dp))
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = contentColor
                        ) {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.labelSmall,
                                color = containerColor,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = contentColor.copy(alpha = 0.8f)
                )
            }

            Icon(
                Icons.Default.ChevronRight,
                contentDescription = null,
                tint = contentColor.copy(alpha = 0.6f)
            )
        }
    }
}

@Composable
private fun StatusOverviewCard(
    systemCount: Int,
    diskUsage: Long
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            StatusItem(
                icon = Icons.Default.Computer,
                label = "已安装系统",
                value = "$systemCount 个"
            )

            VerticalDivider(
                modifier = Modifier
                    .height(40.dp)
                    .width(1.dp)
            )

            StatusItem(
                icon = Icons.Default.Storage,
                label = "磁盘占用",
                value = formatSize(diskUsage)
            )
        }
    }
}

@Composable
private fun StatusItem(
    icon: ImageVector,
    label: String,
    value: String
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun BootstrapSetupCard(
    state: BootstrapState,
    isInstalling: Boolean,
    onInstallClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "运行环境未安装",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    Text(
                        text = "需要先安装 PRoot 运行环境才能使用 Linux 系统",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.7f)
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            when (state) {
                is BootstrapState.Error -> {
                    Column {
                        Text(
                            text = "安装失败: ${state.message}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = onInstallClick,
                            enabled = !isInstalling
                        ) {
                            Text("重试")
                        }
                    }
                }
                else -> {
                    Button(
                        onClick = onInstallClick,
                        enabled = !isInstalling,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isInstalling) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text("安装运行环境")
                    }
                }
            }
        }
    }
}
