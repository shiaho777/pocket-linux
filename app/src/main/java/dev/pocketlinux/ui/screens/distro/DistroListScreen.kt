package dev.pocketlinux.ui.screens.distro

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketlinux.data.model.Distro
import dev.pocketlinux.data.model.DistroCatalog
import dev.pocketlinux.data.repository.DistroRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 发行版选择页面
 * 用于安装新系统时选择要安装的 Linux 发行版
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DistroListScreen(
    onBackClick: () -> Unit,
    onDistroClick: (String) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val repository = remember { DistroRepository(context) }
    val distros = remember { DistroCatalog.all }

    // 异步加载安装状态，避免主线程 I/O
    val installedMap by produceState(initialValue = emptyMap<String, Boolean>()) {
        value = withContext(Dispatchers.IO) {
            distros.associate { it.id to repository.isInstalled(it.id) }
        }
    }
    
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("选择发行版") },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .animateContentSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            item(contentType = "header") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "🐧 选择要安装的 Linux 发行版",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "每个发行版都有其独特的特性，选择最适合你的",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                        )
                    }
                }
            }
            
            // Recommended section
            item(contentType = "section_title") {
                Text(
                    text = "推荐",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }
            
            // Ubuntu - recommended
            val ubuntu = distros.find { it.id == "ubuntu" }
            ubuntu?.let { distro ->
                item(contentType = "distro_card") {
                    DistroCard(
                        distro = distro,
                        isInstalled = installedMap[distro.id] ?: false,
                        isRecommended = true,
                        onClick = { onDistroClick(distro.id) }
                    )
                }
            }
            
            // All distros section
            item(contentType = "section_title") {
                Text(
                    text = "所有发行版",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }
            
            // Other distros
            items(
                distros.filter { it.id != "ubuntu" },
                key = { it.id },
                contentType = { "distro_card" }
            ) { distro ->
                DistroCard(
                    distro = distro,
                    isInstalled = installedMap[distro.id] ?: false,
                    isRecommended = false,
                    onClick = { onDistroClick(distro.id) }
                )
            }
            
            // Footer
            item {
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "更多发行版即将推出...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun DistroCard(
    distro: Distro,
    isInstalled: Boolean,
    isRecommended: Boolean,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (isRecommended) 
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
            else MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Distro icon
            Surface(
                modifier = Modifier.size(56.dp),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface
            ) {
                Icon(
                    painter = painterResource(id = distro.iconRes),
                    contentDescription = distro.name,
                    modifier = Modifier
                        .padding(12.dp)
                        .fillMaxSize(),
                    tint = Color.Unspecified
                )
            }
            
            Spacer(modifier = Modifier.width(16.dp))
            
            // Distro info
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = distro.name,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = distro.version,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (isRecommended) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.primary
                        ) {
                            Text(
                                text = "推荐",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                
                Text(
                    text = distro.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                
                Spacer(modifier = Modifier.height(4.dp))
                
                // Tags
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    distro.tags.take(3).forEach { tag ->
                        AssistChip(
                            onClick = {},
                            label = { 
                                Text(
                                    text = tag,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            modifier = Modifier.height(24.dp)
                        )
                    }
                }
            }
            
            // Status
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (isInstalled) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = "已安装",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = "已安装",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Icon(
                        Icons.Default.ChevronRight,
                        contentDescription = "查看详情",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
